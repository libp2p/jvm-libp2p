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
import java.net.InetSocketAddress
import java.time.Duration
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
 * Envelopes are kept in a buffer bounded by [maxBufferedBytes], so Netty threads never block and a slow or
 * unreachable backend can't take more memory than that. The buffer also keeps recently sent envelopes, so after
 * a reconnect the probe replays what the backend missed. When the buffer fills up with unsent envelopes, the probe
 * drops them and sends a fresh snapshot instead.
 *
 * The probe never interferes with the traffic it observes: a failure inside it is logged and the event is passed on.
 *
 * @param maxBufferedBytes approximate heap the probe may hold for envelopes, unsent and kept for replay
 * @param writeTimeout a write to the backend taking longer than this drops the connection and reconnects
 */
class XrayProbe @JvmOverloads constructor(
    private val ingestAddress: String,
    private val clientName: String,
    private val maxBufferedBytes: Long = DEFAULT_MAX_BUFFERED_BYTES,
    private val writeTimeout: Duration = DEFAULT_WRITE_TIMEOUT
) : AutoCloseable {

    private val ingestHost = ingestAddress.substringBeforeLast(':', "")
    private val ingestPort = ingestAddress.substringAfterLast(':').toIntOrNull() ?: -1

    init {
        require(ingestHost.isNotEmpty() && ingestPort in 1..MAX_PORT) { "Invalid xray ingest address '$ingestAddress', expected host:port" }
        require(maxBufferedBytes >= MIN_BUFFERED_BYTES) { "maxBufferedBytes must be at least $MIN_BUFFERED_BYTES" }
        require(writeTimeout >= MIN_WRITE_TIMEOUT && writeTimeout <= MAX_WRITE_TIMEOUT) {
            "writeTimeout must be between $MIN_WRITE_TIMEOUT and $MAX_WRITE_TIMEOUT"
        }
    }

    private class PeerState(val peerId: PeerId, val upsert: PeerUpsert) {
        var connections = 0
    }

    private class ConnState(val conn: Connection, val alias: Long) {
        /** Null while the connection is not fully set up yet (see [completeConnectionLocked]). */
        var upsert: ConnectionUpsert? = null
        var peer: PeerState? = null
        val streamAliases = mutableSetOf<Long>()
    }

    private class Snapshot(
        val strings: List<String>,
        val peers: List<PeerUpsert>,
        val conns: List<ConnectionUpsert>,
        val streams: List<StreamUpsert>
    ) {
        fun toEnvelopes(): List<Envelope> {
            val envs = mutableListOf<Envelope>()
            envs += Envelope.newBuilder().setSnapshotStart(SnapshotStart.getDefaultInstance()).build()
            strings.forEachIndexed { id, s ->
                envs += Envelope.newBuilder().setStringDef(StringDef.newBuilder().setId(id).setValue(s)).build()
            }
            peers.forEach { envs += Envelope.newBuilder().setPeerUpsert(it).build() }
            conns.forEach { envs += Envelope.newBuilder().setConnectionUpsert(it).build() }
            streams.forEach { envs += Envelope.newBuilder().setStreamUpsert(it).build() }
            envs += Envelope.newBuilder().setSnapshotEnd(SnapshotEnd.getDefaultInstance()).build()
            return envs
        }
    }

    private val lock = ReentrantLock()
    private val pending = lock.newCondition()
    private val droppedCount = AtomicLong()
    private val failureLogged = AtomicBoolean()

    @Volatile
    private var closed = false

    // guarded by lock
    private val buffer = XrayEnvelopeBuffer(maxBufferedBytes)
    private var nextSeq = 1L

    /** Nothing is buffered until the sink sends the next snapshot: before the first one, and after an overflow. */
    private var snapshotNeeded = true

    /** Envelopes are being dropped until the next snapshot (after an overflow or a resync). */
    private var dropping = false
    private val strings = mutableListOf<String>()
    private val stringIds = mutableMapOf<String, Int>()
    private val peers = mutableMapOf<PeerId, PeerState>()
    private val conns = mutableMapOf<Connection, ConnState>()
    private val streams = mutableMapOf<Long, StreamUpsert>()
    private var nextPeerAlias = 0L
    private var nextConnAlias = 0L
    private var nextStreamAlias = 0L
    private var sink: XrayIngestSink? = null

    /** Resolves the ingest host on every connect attempt. Replaced in tests. */
    internal var resolveAddress: (String, Int) -> InetSocketAddress = ::InetSocketAddress

    /** Number of envelopes dropped, because the buffer was full of unsent envelopes or one could not be sent. */
    val dropped: Long get() = droppedCount.get()

    /** Approximate heap held by buffered envelopes. */
    val bufferedBytes: Long get() = lock.withLock { buffer.bytes }

    /** Registers the stream tap and connection handler on the host builder. */
    fun install(builder: Builder) {
        builder.debug { streamHandler.addHandler { stream -> guarded { stream.pushHandler(StreamTap(stream)) } } }
        builder.connectionHandlers {
            add(
                ConnectionHandler {
                    if (!closed) guarded { onConnection(it) }
                }
            )
        }
    }

    /** Starts connecting to the ingest backend in the background (reconnecting on failure). */
    fun start(localPeerId: PeerId) {
        val newSink = lock.withLock {
            check(!closed) { "Closed" }
            check(sink == null) { "Already started" }
            XrayIngestSink(this, ingestHost, ingestPort, localPeerId, clientName, writeTimeout).also { sink = it }
        }
        newSink.start()
    }

    /** Waits until the backend has accepted the probe and received the initial snapshot. */
    fun awaitAttach(timeout: Duration): Boolean =
        checkNotNull(lock.withLock { sink }) { "Not started" }.attached.await(timeout.toMillis(), TimeUnit.MILLISECONDS)

    /** Stops capturing, frees the buffered envelopes and stops the sink. */
    override fun close() {
        val oldSink = lock.withLock {
            if (closed) return
            closed = true
            buffer.clear(nextSeq)
            peers.clear()
            conns.clear()
            streams.clear()
            pending.signalAll()
            sink
        }
        oldSink?.close()
    }

    /**
     * Called by the sink after the handshake. Either rewinds the buffer so that the sink replays from
     * `lastAckedSeq + 1`, returning no envelopes, or returns a full snapshot to send first.
     * Returns null when the probe is closed.
     */
    internal fun catchUp(lastAckedSeq: Long): List<Envelope>? {
        val snapshot = lock.withLock {
            if (closed) return null
            if (!snapshotNeeded && lastAckedSeq > 0 && buffer.rewind(lastAckedSeq + 1, nextSeq)) return emptyList()
            snapshotLocked()
        }
        return snapshot.toEnvelopes()
    }

    /**
     * Called by the sink: waits up to [timeoutMs] for envelopes to send. Returns a full snapshot instead
     * when the buffer overflowed, and null when the probe is closed.
     */
    internal fun nextBatch(timeoutMs: Long, maxBatchBytes: Long): List<Envelope>? {
        val snapshot = lock.withLock {
            if (closed) return null
            if (!snapshotNeeded && !buffer.hasUnsent) pending.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (closed) return null
            if (!snapshotNeeded) return buffer.takeUnsent(maxBatchBytes)
            snapshotLocked()
        }
        return snapshot.toEnvelopes()
    }

    /**
     * Captures the current state. Every live envelope emitted afterwards applies on top of it,
     * and nothing emitted before it is useful any more. The envelopes are built outside the lock.
     */
    private fun snapshotLocked(): Snapshot {
        if (dropping) logger.info("xray probe resynced after dropping ${droppedCount.get()} envelopes in total")
        snapshotNeeded = false
        dropping = false
        buffer.clear(nextSeq)
        return Snapshot(
            strings.toList(),
            peers.values.map { it.upsert },
            conns.values.mapNotNull { it.upsert },
            streams.values.toList()
        )
    }

    private fun emitLocked(env: Envelope.Builder) {
        if (closed) return
        if (snapshotNeeded) {
            if (dropping) droppedCount.incrementAndGet()
            return
        }
        env.seq = nextSeq++
        env.observedAtNs = nowNs()
        if (buffer.add(env.build())) {
            pending.signal()
        } else {
            overflowLocked(1)
        }
    }

    /**
     * The sink fell behind by more than the buffer holds: [notEmitted] envelopes don't fit.
     * Drops them with everything unsent and has the sink send a snapshot.
     */
    private fun overflowLocked(notEmitted: Int) {
        if (!dropping) logger.warn("xray probe buffer is full ($maxBufferedBytes bytes), dropping envelopes and resyncing")
        dropAllLocked(notEmitted)
    }

    /**
     * Called by the sink when it had to drop envelopes it could not send ([sinkDropped] of them):
     * the rest is useless without them.
     */
    internal fun resync(sinkDropped: Int) = lock.withLock {
        droppedCount.addAndGet(sinkDropped.toLong())
        if (!closed && !snapshotNeeded) dropAllLocked(0)
    }

    /** Called by the sink when it had to skip snapshot envelopes it could not send. */
    internal fun countDropped(count: Int) {
        droppedCount.addAndGet(count.toLong())
    }

    /**
     * Drops everything buffered until the next snapshot. Burns a seq so that a backend which never saw
     * the dropped envelopes can't be replayed onto.
     */
    private fun dropAllLocked(notEmitted: Int) {
        droppedCount.addAndGet(buffer.unsentCount + notEmitted.toLong())
        dropping = true
        nextSeq++
        buffer.clear(nextSeq)
        snapshotNeeded = true
        pending.signal()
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
            if (closed) return
            val existing = conns[conn]
            // don't announce a connection that is already gone
            if (existing == null && conn.closeFuture().isDone) return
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
            if (closed) return -1
            val existing = conns[conn]
            if (existing == null && conn.closeFuture().isDone) return -1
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
        if (closed || alias !in streams) return
        var index = buf.readerIndex()
        val end = buf.writerIndex()
        // a single write can be bigger than the ingest message cap, so it is split in chunks
        val chunks = (end - index + MAX_CHUNK_DATA - 1) / MAX_CHUNK_DATA
        if (snapshotNeeded) {
            if (dropping) droppedCount.addAndGet(chunks.toLong())
            return
        }
        // make room for the whole write before copying any of it
        if (!buffer.makeRoom(end - index + chunks * CHUNK_ENVELOPE_COST)) {
            overflowLocked(chunks)
            return
        }
        while (index < end) {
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
            if (evt is ProtocolNegotiationSucceeded && alias < 0 && !closed) {
                guarded { alias = onStreamNegotiated(stream, evt.proto) }
            }
            ctx.fireUserEventTriggered(evt)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (alias >= 0 && !closed && msg is ByteBuf) guarded { onStreamChunk(alias, Direction.DIRECTION_IN, msg) }
            ctx.fireChannelRead(msg)
        }

        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            if (alias >= 0 && !closed && msg is ByteBuf) guarded { onStreamChunk(alias, Direction.DIRECTION_OUT, msg) }
            ctx.write(msg, promise)
        }
    }

    companion object {
        const val DEFAULT_MAX_BUFFERED_BYTES = 64L shl 20

        @JvmField
        val DEFAULT_WRITE_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** Largest chunk payload per envelope: well under [XrayWire.MAX_MESSAGE_SIZE] with the envelope fields. */
        internal const val MAX_CHUNK_DATA = 256 shl 10

        /** Upper bound of a chunk envelope's cost on top of its data (fields, tags and [XrayEnvelopeBuffer.ENVELOPE_OVERHEAD]). */
        private const val CHUNK_ENVELOPE_COST = 64 + XrayEnvelopeBuffer.ENVELOPE_OVERHEAD

        /**
         * Room for the largest realistic single write, a 10 MiB gossip RPC, with the chunk overhead and
         * other traffic on top. A smaller buffer would overflow and resync on every such write.
         */
        const val MIN_BUFFERED_BYTES = 16L shl 20

        private const val MAX_PORT = 65535
        private val MIN_WRITE_TIMEOUT: Duration = Duration.ofMillis(1)
        private val MAX_WRITE_TIMEOUT: Duration = Duration.ofDays(1)

        private val logger = LoggerFactory.getLogger(XrayProbe::class.java)

        private fun direction(initiator: Boolean) =
            if (initiator) Direction.DIRECTION_OUT else Direction.DIRECTION_IN

        private fun nowNs(): Long {
            val now = java.time.Instant.now()
            return now.epochSecond * 1_000_000_000L + now.nano
        }
    }
}
