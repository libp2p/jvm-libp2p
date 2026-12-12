package io.libp2p.tools.xray

import com.google.protobuf.UnsafeByteOperations
import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.dsl.Builder
import io.libp2p.etc.events.ProtocolNegotiationSucceeded
import io.libp2p.tools.xray.pb.XrayProto.CloseReason
import io.libp2p.tools.xray.pb.XrayProto.ConnectionClosed
import io.libp2p.tools.xray.pb.XrayProto.ConnectionUpsert
import io.libp2p.tools.xray.pb.XrayProto.Direction
import io.libp2p.tools.xray.pb.XrayProto.Envelope
import io.libp2p.tools.xray.pb.XrayProto.PeerUpsert
import io.libp2p.tools.xray.pb.XrayProto.SnapshotEnd
import io.libp2p.tools.xray.pb.XrayProto.SnapshotStart
import io.libp2p.tools.xray.pb.XrayProto.StreamChunk
import io.libp2p.tools.xray.pb.XrayProto.StreamClosed
import io.libp2p.tools.xray.pb.XrayProto.StreamUpsert
import io.libp2p.tools.xray.pb.XrayProto.StringDef
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufUtil
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Client side probe for the xray bandwidth profiler (https://github.com/ethp2p/xray).
 *
 * Captures every byte of every libp2p stream after multistream negotiation and ships it,
 * together with peer/connection/stream metadata, to the xray backend ingest listener.
 *
 * Usage (Java builder code):
 * ```
 * XrayProbe probe = new XrayProbe("127.0.0.1:9000", "teku/v25.1.0");
 * Host host = BuilderJKt.hostJ(Defaults.None, b -> { ...; probe.install(b); });
 * probe.start(host.getPeerId());
 * probe.awaitAttach(Duration.ofSeconds(10)); // optional
 * ```
 *
 * Envelopes are queued in a bounded queue and dropped when it is full, so Netty threads never block.
 * A drop forces a reconnect with a fresh snapshot so the backend metadata stays consistent.
 */
class XrayProbe @JvmOverloads constructor(
    private val ingestAddress: String,
    private val clientName: String,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY
) : AutoCloseable {

    private class ConnState(val conn: Connection, val upsert: ConnectionUpsert) {
        val streamAliases = mutableSetOf<Long>()
    }

    private class StreamState(val upsert: StreamUpsert, val conn: ConnState)

    private val lock = Any()
    internal val queue: BlockingQueue<Envelope> = ArrayBlockingQueue(queueCapacity)
    private val droppedCount = AtomicLong()

    @Volatile
    internal var resyncRequested = false
        private set

    // guarded by lock
    private var nextSeq = 1L
    private val strings = mutableListOf<String>()
    private val stringIds = mutableMapOf<String, Int>()
    private val peers = mutableMapOf<PeerId, PeerUpsert>()
    private val conns = mutableMapOf<Connection, ConnState>()
    private val streams = mutableMapOf<Long, StreamState>()
    private var nextConnAlias = 0L
    private var nextStreamAlias = 0L

    @Volatile
    private var sink: XrayIngestSink? = null

    /** Number of envelopes dropped because the send queue was full. */
    val dropped: Long get() = droppedCount.get()

    /** Registers the stream tap and connection handler on the host builder. */
    fun install(builder: Builder) {
        builder.debug { streamHandler.addHandler { stream -> stream.pushHandler(StreamTap(stream)) } }
        builder.connectionHandlers { add(ConnectionHandler { ensureConnection(it) }) }
    }

    /** Starts connecting to the ingest backend in the background (reconnecting on failure). */
    fun start(localPeerId: PeerId) {
        check(sink == null) { "Already started" }
        sink = XrayIngestSink(this, ingestAddress, localPeerId, clientName).also { it.start() }
    }

    /** Waits until the backend has accepted the probe and received the initial snapshot. */
    fun awaitAttach(timeout: Duration): Boolean =
        checkNotNull(sink) { "Not started" }.attached.await(timeout.toMillis(), TimeUnit.MILLISECONDS)

    override fun close() {
        sink?.close()
    }

    /**
     * Clears the pending queue and returns the current state as snapshot envelopes (seq = 0).
     * Done atomically so that every live envelope queued afterwards applies on top of the snapshot.
     */
    internal fun resetAndSnapshot(): List<Envelope> = synchronized(lock) {
        queue.clear()
        resyncRequested = false
        val envs = mutableListOf<Envelope>()
        envs += Envelope.newBuilder().setSnapshotStart(SnapshotStart.getDefaultInstance()).build()
        strings.forEachIndexed { id, s ->
            envs += Envelope.newBuilder().setStringDef(StringDef.newBuilder().setId(id).setValue(s)).build()
        }
        peers.values.forEach { envs += Envelope.newBuilder().setPeerUpsert(it).build() }
        conns.values.forEach { envs += Envelope.newBuilder().setConnectionUpsert(it.upsert).build() }
        streams.values.forEach { envs += Envelope.newBuilder().setStreamUpsert(it.upsert).build() }
        envs += Envelope.newBuilder().setSnapshotEnd(SnapshotEnd.getDefaultInstance()).build()
        envs
    }

    private fun emitLocked(env: Envelope.Builder) {
        env.seq = nextSeq++
        env.observedAtNs = nowNs()
        if (!queue.offer(env.build())) {
            if (droppedCount.getAndIncrement() == 0L) {
                logger.warn("xray probe send queue is full, dropping envelopes and resyncing")
            }
            resyncRequested = true
        }
    }

    private fun internLocked(s: String): Int =
        stringIds.getOrPut(s) {
            val id = strings.size
            strings += s
            emitLocked(Envelope.newBuilder().setStringDef(StringDef.newBuilder().setId(id).setValue(s)))
            id
        }

    private fun ensureConnection(conn: Connection): ConnState {
        val (state, isNew) = synchronized(lock) {
            conns[conn]?.let { return@synchronized it to false }
            val peerId = conn.secureSession().remoteId
            val peer = peers.getOrPut(peerId) {
                PeerUpsert.newBuilder()
                    .setPeerAlias(peers.size.toLong())
                    .setPeerId(UnsafeByteOperations.unsafeWrap(peerId.bytes))
                    .build()
                    .also { emitLocked(Envelope.newBuilder().setPeerUpsert(it)) }
            }
            val upsert = ConnectionUpsert.newBuilder()
                .setConnAlias(nextConnAlias++)
                .setPeerAlias(peer.peerAlias)
                .setRemoteAddr(conn.remoteAddress().toString())
                .setLocalAddr(conn.localAddress().toString())
                .setDirection(direction(conn.isInitiator))
                .setTransportId(internLocked(conn.transport().javaClass.simpleName))
                .setSecurityId(internLocked(conn.secureSession().javaClass.simpleName))
                .setMuxerId(internLocked(conn.muxerSession().javaClass.simpleName))
                .setOpenedAtNs(nowNs())
                .build()
            emitLocked(Envelope.newBuilder().setConnectionUpsert(upsert))
            ConnState(conn, upsert).also { conns[conn] = it } to true
        }
        if (isNew) conn.closeFuture().whenComplete { _, _ -> onConnectionClosed(conn) }
        return state
    }

    private fun onConnectionClosed(conn: Connection) = synchronized(lock) {
        val state = conns.remove(conn) ?: return@synchronized
        val closedAt = nowNs()
        state.streamAliases.forEach { alias ->
            streams.remove(alias)
            emitLocked(
                Envelope.newBuilder().setStreamClosed(
                    StreamClosed.newBuilder()
                        .setStreamAlias(alias)
                        .setClosedAtNs(closedAt)
                        .setReason(CloseReason.CLOSE_REASON_CONN_CLOSED)
                )
            )
        }
        emitLocked(
            Envelope.newBuilder().setConnectionClosed(
                ConnectionClosed.newBuilder().setConnAlias(state.upsert.connAlias).setClosedAtNs(closedAt)
            )
        )
    }

    private fun onStreamNegotiated(stream: Stream, protocol: String): Long {
        val conn = ensureConnection(stream.connection)
        return synchronized(lock) {
            val alias = nextStreamAlias++
            val upsert = StreamUpsert.newBuilder()
                .setStreamAlias(alias)
                .setConnAlias(conn.upsert.connAlias)
                .setDirection(direction(stream.isInitiator))
                .setProtocolId(internLocked(protocol))
                .setOpenedAtNs(nowNs())
                .build()
            // the connection may have been closed concurrently: then the stream is not tracked
            if (conns[conn.conn] === conn) {
                streams[alias] = StreamState(upsert, conn)
                conn.streamAliases += alias
                emitLocked(Envelope.newBuilder().setStreamUpsert(upsert))
            }
            alias
        }
    }

    private fun onStreamChunk(alias: Long, direction: Direction, buf: ByteBuf) {
        val data = UnsafeByteOperations.unsafeWrap(ByteBufUtil.getBytes(buf))
        synchronized(lock) {
            if (alias !in streams) return
            emitLocked(
                Envelope.newBuilder().setStreamChunk(
                    StreamChunk.newBuilder().setStreamAlias(alias).setDirection(direction).setData(data)
                )
            )
        }
    }

    private fun onStreamClosed(alias: Long) = synchronized(lock) {
        val state = streams.remove(alias) ?: return@synchronized
        state.conn.streamAliases -= alias
        emitLocked(
            Envelope.newBuilder().setStreamClosed(
                StreamClosed.newBuilder()
                    .setStreamAlias(alias)
                    .setClosedAtNs(nowNs())
                    .setReason(CloseReason.CLOSE_REASON_CLOSE)
            )
        )
    }

    /**
     * Installed right after the multistream negotiator: everything it sees after
     * [ProtocolNegotiationSucceeded] is application protocol bytes.
     * All callbacks run on the stream's event loop.
     */
    private inner class StreamTap(private val stream: Stream) : ChannelDuplexHandler() {
        private var alias = -1L

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            if (evt is ProtocolNegotiationSucceeded && alias < 0) {
                alias = onStreamNegotiated(stream, evt.proto)
            }
            ctx.fireUserEventTriggered(evt)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (alias >= 0 && msg is ByteBuf && msg.isReadable) onStreamChunk(alias, Direction.DIRECTION_IN, msg)
            ctx.fireChannelRead(msg)
        }

        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            if (alias >= 0 && msg is ByteBuf && msg.isReadable) onStreamChunk(alias, Direction.DIRECTION_OUT, msg)
            ctx.write(msg, promise)
        }

        override fun channelInactive(ctx: ChannelHandlerContext) {
            if (alias >= 0) onStreamClosed(alias)
            ctx.fireChannelInactive()
        }
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 65536
        private val logger = LoggerFactory.getLogger(XrayProbe::class.java)

        private fun direction(initiator: Boolean) =
            if (initiator) Direction.DIRECTION_OUT else Direction.DIRECTION_IN

        private fun nowNs(): Long {
            val now = java.time.Instant.now()
            return now.epochSecond * 1_000_000_000L + now.nano
        }
    }
}
