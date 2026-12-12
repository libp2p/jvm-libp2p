package io.libp2p.tools.xray

import com.google.protobuf.UnsafeByteOperations
import io.libp2p.core.PeerId
import io.libp2p.tools.xray.pb.XrayProto.ClientHello
import io.libp2p.tools.xray.pb.XrayProto.ServerHello
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.Socket
import java.net.UnknownHostException
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * Streams the probe envelopes to the xray backend ingest listener (`host:port`) over TCP
 * on a dedicated thread. Reconnects on failure. After each handshake it replays what the backend
 * missed if the probe still has it (`ServerHello.last_acked_seq`), and sends a full snapshot otherwise.
 */
internal class XrayIngestSink(
    private val probe: XrayProbe,
    ingestAddress: String,
    private val localPeerId: PeerId,
    private val clientName: String,
    private val writeTimeout: Duration
) : Thread("xray-ingest-sink") {

    private val host = ingestAddress.substringBeforeLast(':')
    private val port = ingestAddress.substringAfterLast(':').toInt()
    private val bootId = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val startedAtNs = ManagementFactory.getRuntimeMXBean().startTime * 1_000_000L
    val attached = CountDownLatch(1)

    @Volatile
    private var closed = false

    // guarded by this
    private var socket: Socket? = null

    /** System.nanoTime() when the current write started, 0 when not writing. */
    @Volatile
    private var writeStartedNs = 0L

    init {
        isDaemon = true
    }

    override fun run() {
        val watchdog = Thread(::watchWrites, "xray-ingest-write-watchdog").apply { isDaemon = true }
        watchdog.start()
        try {
            while (!closed) {
                val s = openSocket() ?: break
                try {
                    s.use { session(it) }
                } catch (e: IOException) {
                    if (!closed) logger.debug("xray ingest connection to $host:$port failed: $e")
                } catch (e: InterruptedException) {
                    break
                }
                if (!closed) {
                    try {
                        sleep(RECONNECT_DELAY_MS)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            watchdog.interrupt()
        }
    }

    /** Registers a new socket, unless the sink is closed: then no further session can open. */
    @Synchronized
    private fun openSocket(): Socket? = if (closed) null else Socket().also { socket = it }

    private fun session(s: Socket) {
        // resolved on every attempt, so a failed or changed lookup recovers
        val address = probe.resolveAddress(host, port)
        if (address.isUnresolved) throw UnknownHostException(host)
        s.connect(address, CONNECT_TIMEOUT_MS)
        s.tcpNoDelay = true
        s.soTimeout = CONNECT_TIMEOUT_MS
        val out = BufferedOutputStream(s.getOutputStream(), BUFFER_SIZE)
        val hello = ClientHello.newBuilder()
            .setProtocolVersion(XrayWire.INGEST_PROTOCOL_VERSION)
            .setPeerId(UnsafeByteOperations.unsafeWrap(localPeerId.bytes))
            .setClientName(clientName)
            .setBootId(UnsafeByteOperations.unsafeWrap(bootId))
            .setStartedAtNs(startedAtNs)
            .build()
        withDeadline(out) { XrayWire.write(out, XrayWire.CLIENT_HELLO, hello) }
        val input = BufferedInputStream(s.getInputStream())
        val serverHello = XrayWire.read(input, XrayWire.SERVER_HELLO, ServerHello.parser())
        if (serverHello.protocolVersion != XrayWire.INGEST_PROTOCOL_VERSION) {
            throw IOException("Unsupported xray ingest protocol version ${serverHello.protocolVersion}")
        }
        s.soTimeout = 0
        val backendGone = watchForClose(input)

        val catchUp = probe.catchUp(serverHello.lastAckedSeq)
        withDeadline(out) { catchUp.forEach { XrayWire.write(out, XrayWire.ENVELOPE, it) } }
        logger.info(
            "xray probe attached to $host:$port as source ${serverHello.sourceId}" +
                if (catchUp.isEmpty()) ", replaying from seq ${serverHello.lastAckedSeq + 1}" else " with a snapshot"
        )
        attached.countDown()

        while (!closed && backendGone.count > 0) {
            val batch = probe.nextBatch(POLL_MS, BATCH_BYTES)
            if (batch.isNotEmpty()) withDeadline(out) { batch.forEach { XrayWire.write(out, XrayWire.ENVELOPE, it) } }
        }
        if (backendGone.count == 0L) throw IOException("xray backend closed the connection")
    }

    /** Runs [writes] and flushes [out] under the write deadline enforced by [watchWrites]. */
    private inline fun withDeadline(out: BufferedOutputStream, writes: () -> Unit) {
        writeStartedNs = System.nanoTime()
        try {
            writes()
            out.flush()
        } finally {
            writeStartedNs = 0
        }
    }

    /**
     * A socket timeout only covers reads: a backend that stays connected but stops reading would block
     * a write forever. Closes the socket when a write takes longer than [writeTimeout], so the sink reconnects.
     */
    private fun watchWrites() {
        val timeoutNs = writeTimeout.toNanos()
        while (!closed) {
            try {
                sleep(minOf(writeTimeout.toMillis(), WATCHDOG_PERIOD_MS))
            } catch (e: InterruptedException) {
                return
            }
            val started = writeStartedNs
            if (started != 0L && System.nanoTime() - started > timeoutNs) {
                logger.debug("xray ingest write blocked for more than $writeTimeout, reconnecting")
                closeSocket()
            }
        }
    }

    /**
     * The backend sends nothing after the ServerHello, so a read only returns at end of stream or
     * on error. Without this a dropped connection goes unnoticed until the next write, which never
     * comes while the host is idle.
     */
    private fun watchForClose(input: BufferedInputStream): CountDownLatch {
        val gone = CountDownLatch(1)
        Thread({
            try {
                while (input.read() >= 0) {
                    // nothing expected from the backend
                }
            } catch (ignored: IOException) {
            } finally {
                gone.countDown()
            }
        }, "xray-ingest-close-watcher").apply { isDaemon = true }.start()
        return gone
    }

    @Synchronized
    private fun closeSocket() {
        socket?.close()
    }

    /** Stops the sink and waits for its thread to finish. */
    fun close() {
        synchronized(this) {
            closed = true
            socket?.close()
        }
        interrupt()
        if (currentThread() != this) join(CLOSE_TIMEOUT_MS)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(XrayIngestSink::class.java)
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val RECONNECT_DELAY_MS = 250L
        private const val POLL_MS = 100L
        private const val BATCH_BYTES = 256L shl 10
        private const val BUFFER_SIZE = 64 * 1024
        private const val WATCHDOG_PERIOD_MS = 250L
        private const val CLOSE_TIMEOUT_MS = 5000L
    }
}
