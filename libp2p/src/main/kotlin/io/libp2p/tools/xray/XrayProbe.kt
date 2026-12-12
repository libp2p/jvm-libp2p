package io.libp2p.tools.xray

import com.google.protobuf.UnsafeByteOperations
import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.dsl.Builder
import io.libp2p.core.security.SecureChannel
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
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
 *
 * The probe never interferes with the traffic it observes: a failure inside it is logged and the event is passed on.
 */
class XrayProbe @JvmOverloads constructor(
    private val ingestAddress: String,
    private val clientName: String,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY
) : AutoCloseable {

    private class PeerState(val peerId: PeerId, val upsert: PeerUpsert) {
        var connections = 0
    }

    private class ConnState(val conn: Connection, val alias: Long) {
        /** Null while the connection is not fully set up yet (see [completeConnectionLocked]). */
        var upsert: ConnectionUpsert? = null
        var peer: PeerState? = null
        val streamAliases = mutableSetOf<Long>()
    }

    private val lock = ReentrantLock()
    internal val queue: BlockingQueue<Envelope> = ArrayBlockingQueue(queueCapacity)
    private val droppedCount = AtomicLong()
    private val failureLogged = AtomicBoolean()

    @Volatile
    internal var resyncRequested = false
        private set

    // guarded by lock
    private var nextSeq = 1L
    private val strings = mutableListOf<String>()
    private val stringIds = mutableMapOf<String, Int>()
    private val peers = mutableMapOf<PeerId, PeerState>()
    private val conns = mutableMapOf<Connection, ConnState>()
    private val streams = mutableMapOf<Long, StreamUpsert>()
    private var nextPeerAlias = 0L
    private var nextConnAlias = 0L
    private var nextStreamAlias = 0L

    @Volatile
    private var sink: XrayIngestSink? = null

    /** Number of envelopes dropped because the send queue was full. */
    val dropped: Long get() = droppedCount.get()

    /** Registers the stream tap and connection handler on the host builder. */
    fun install(builder: Builder) {
        builder.debug { streamHandler.addHandler { stream -> stream.pushHandler(StreamTap(stream)) } }
        builder.connectionHandlers {
            add(
                ConnectionHandler {
                    guarded { onConnection(it) }
                }
            )
        }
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
    internal fun resetAndSnapshot(): List<Envelope> = lock.withLock {
        queue.clear()
        resyncRequested = false
        val envs = mutableListOf<Envelope>()
        envs += Envelope.newBuilder().setSnapshotStart(SnapshotStart.getDefaultInstance()).build()
        strings.forEachIndexed { id, s ->
            envs += Envelope.newBuilder().setStringDef(StringDef.newBuilder().setId(id).setValue(s)).build()
        }
        peers.values.forEach { envs += Envelope.newBuilder().setPeerUpsert(it.upsert).build() }
        conns.values.forEach { state -> state.upsert?.let { envs += Envelope.newBuilder().setConnectionUpsert(it).build() } }
        streams.values.forEach { envs += Envelope.newBuilder().setStreamUpsert(it).build() }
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

    private fun onConnection(conn: Connection) {
        val isNew = lock.withLock {
            val existing = conns[conn]
            val state = existing ?: ConnState(conn, nextConnAlias++).also { conns[conn] = it }
            completeConnectionLocked(state)
            existing == null
        }
        if (isNew) conn.closeFuture().whenComplete { _, _ -> guarded { onConnectionClosed(conn) } }
    }

    /**
     * Announces the connection (and its peer, if it has no other connection) once it is fully set up.
     * On an outbound QUIC connection, inbound streams can be negotiated before the secure session is set:
     * such a connection stays pending, its streams are tracked right away (the backend only needs the
     * stream's protocol to decode it), and it is announced when the connection handler runs.
     */
    private fun completeConnectionLocked(state: ConnState) {
        if (state.upsert != null) return
        val conn = state.conn
        val secureSession: SecureChannel.Session
        val muxerName: String
        val remoteAddr: String
        val localAddr: String
        try {
            secureSession = conn.secureSession()
            muxerName = conn.muxerSession().javaClass.simpleName
            remoteAddr = conn.remoteAddress().toString()
            localAddr = conn.localAddress().toString()
        } catch (e: Exception) {
            // not set up yet (a lateinit session): stays pending until the connection handler runs
            logger.trace("xray probe: connection not set up yet", e)
            return
        }
        val peerId = secureSession.remoteId
        val peer = peers.getOrPut(peerId) {
            PeerState(
                peerId,
                PeerUpsert.newBuilder()
                    .setPeerAlias(nextPeerAlias++)
                    .setPeerId(UnsafeByteOperations.unsafeWrap(peerId.bytes))
                    .build()
            ).also { emitLocked(Envelope.newBuilder().setPeerUpsert(it.upsert)) }
        }
        val upsert = ConnectionUpsert.newBuilder()
            .setConnAlias(state.alias)
            .setPeerAlias(peer.upsert.peerAlias)
            .setRemoteAddr(remoteAddr)
            .setLocalAddr(localAddr)
            .setDirection(direction(conn.isInitiator))
            .setTransportId(internLocked(conn.transport().javaClass.simpleName))
            .setSecurityId(internLocked(secureSession.javaClass.simpleName))
            .setMuxerId(internLocked(muxerName))
            .setOpenedAtNs(nowNs())
            .build()
        peer.connections++
        state.peer = peer
        state.upsert = upsert
        emitLocked(Envelope.newBuilder().setConnectionUpsert(upsert))
    }

    private fun onConnectionClosed(conn: Connection) {
        lock.withLock { onConnectionClosedLocked(conn) }
    }

    private fun onConnectionClosedLocked(conn: Connection) {
        val state = conns.remove(conn) ?: return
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
        val upsert = state.upsert ?: return
        emitLocked(
            Envelope.newBuilder().setConnectionClosed(
                ConnectionClosed.newBuilder().setConnAlias(upsert.connAlias).setClosedAtNs(closedAt)
            )
        )
        // the backend drops a peer with its last connection, so it has to be announced again when it comes back
        val peer = state.peer!!
        if (--peer.connections == 0) peers.remove(peer.peerId)
    }

    /** Returns the stream alias, or -1 if the stream is not tracked. */
    private fun onStreamNegotiated(stream: Stream, protocol: String): Long {
        val conn = stream.connection
        val (alias, isNewConn) = lock.withLock {
            val existing = conns[conn]
            val state = existing ?: ConnState(conn, nextConnAlias++).also { conns[conn] = it }
            completeConnectionLocked(state)
            val alias = nextStreamAlias++
            val upsert = StreamUpsert.newBuilder()
                .setStreamAlias(alias)
                .setConnAlias(state.alias)
                .setDirection(direction(stream.isInitiator))
                .setProtocolId(internLocked(protocol))
                .setOpenedAtNs(nowNs())
                .build()
            streams[alias] = upsert
            state.streamAliases += alias
            emitLocked(Envelope.newBuilder().setStreamUpsert(upsert))
            alias to (existing == null)
        }
        if (isNewConn) conn.closeFuture().whenComplete { _, _ -> guarded { onConnectionClosed(conn) } }
        // the stream ends on full close: after a local half-close (closeWrite) the response still has to be read
        stream.closeFuture().whenComplete { _, _ -> guarded { onStreamClosed(conn, alias) } }
        return alias
    }

    private fun onStreamChunk(alias: Long, direction: Direction, buf: ByteBuf) {
        lock.withLock { onStreamChunkLocked(alias, direction, buf) }
    }

    private fun onStreamChunkLocked(alias: Long, direction: Direction, buf: ByteBuf) {
        if (alias !in streams) return
        var index = buf.readerIndex()
        val end = buf.writerIndex()
        while (index < end) {
            // a single write can be bigger than the ingest message cap
            val length = minOf(end - index, MAX_CHUNK_DATA)
            val data = ByteArray(length)
            buf.getBytes(index, data)
            emitLocked(
                Envelope.newBuilder().setStreamChunk(
                    StreamChunk.newBuilder()
                        .setStreamAlias(alias)
                        .setDirection(direction)
                        .setData(UnsafeByteOperations.unsafeWrap(data))
                )
            )
            index += length
        }
    }

    private fun onStreamClosed(conn: Connection, alias: Long) {
        lock.withLock { onStreamClosedLocked(conn, alias) }
    }

    private fun onStreamClosedLocked(conn: Connection, alias: Long) {
        streams.remove(alias) ?: return
        conns[conn]?.streamAliases?.remove(alias)
        emitLocked(
            Envelope.newBuilder().setStreamClosed(
                StreamClosed.newBuilder()
                    .setStreamAlias(alias)
                    .setClosedAtNs(nowNs())
                    .setReason(CloseReason.CLOSE_REASON_CLOSE)
            )
        )
    }

    /** Runs a probe callback, so that a probe bug never reaches the traffic it observes. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            if (failureLogged.compareAndSet(false, true)) {
                logger.warn("xray probe callback failed, further failures are logged at debug", e)
            } else {
                logger.debug("xray probe callback failed", e)
            }
        }
    }

    /**
     * Installed right after the multistream negotiator: everything it sees after
     * [ProtocolNegotiationSucceeded] is application protocol bytes.
     * All callbacks run on the stream's event loop and always pass the event on.
     */
    private inner class StreamTap(private val stream: Stream) : ChannelDuplexHandler() {
        private var alias = -1L

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            if (evt is ProtocolNegotiationSucceeded && alias < 0) {
                guarded { alias = onStreamNegotiated(stream, evt.proto) }
            }
            ctx.fireUserEventTriggered(evt)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (alias >= 0 && msg is ByteBuf) guarded { onStreamChunk(alias, Direction.DIRECTION_IN, msg) }
            ctx.fireChannelRead(msg)
        }

        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            if (alias >= 0 && msg is ByteBuf) guarded { onStreamChunk(alias, Direction.DIRECTION_OUT, msg) }
            ctx.write(msg, promise)
        }
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 65536

        /** Largest chunk payload per envelope: well under [XrayWire.MAX_MESSAGE_SIZE] with the envelope fields. */
        internal const val MAX_CHUNK_DATA = 256 shl 10

        private val logger = LoggerFactory.getLogger(XrayProbe::class.java)

        private fun direction(initiator: Boolean) =
            if (initiator) Direction.DIRECTION_OUT else Direction.DIRECTION_IN

        private fun nowNs(): Long {
            val now = java.time.Instant.now()
            return now.epochSecond * 1_000_000_000L + now.nano
        }
    }
}
