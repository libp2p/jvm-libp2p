package io.libp2p.tools.xray

import com.google.protobuf.UnsafeByteOperations
import io.libp2p.core.PeerId
import io.libp2p.tools.xray.pb.XrayProto.ClientHello
import io.libp2p.tools.xray.pb.XrayProto.Envelope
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
    private val host: String,
    private val port: Int,
    private val localPeerId: PeerId,
    private val clientName: String,
    private val writeTimeout: Duration
) : Thread("xray-ingest-sink") {

    /** Logs at warn at most once per [WARN_INTERVAL_NS], at debug otherwise. */
    private class RateLimitedLog {
        @Volatile
        private var lastWarnNs = 0L

        fun warn(message: String, e: Throwable?) {
            val now = System.nanoTime()
            if (lastWarnNs == 0L || now - lastWarnNs > WARN_INTERVAL_NS) {
                lastWarnNs = now
                logger.warn(message, e)
            } else {
                logger.debug(message, e)
            }
        }
    }

    /** The write progress of one session; the watchdog only ever closes that session's socket. */
    private class WriteProgress(val socket: Socket) {
        /** System.nanoTime() of the last progress of the current write, 0 when not writing. */
        @Volatile
        var sinceNs = 0L
    }

    private val bootId = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val startedAtNs = processStartNs()
    val attached = CountDownLatch(1)

    @Volatile
    private var closed = false

    // guarded by this
    private var socket: Socket? = null

    @Volatile
    private var progress: WriteProgress? = null

    private val sessionFailureLog = RateLimitedLog()
    private val oversizedLog = RateLimitedLog()
    private val watchdogFailureLog = RateLimitedLog()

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
                } catch (e: Throwable) {
                    // nothing may end the sink: the probe would overflow and never resync
                    if (!closed) {
                        sessionFailureLog.warn("xray ingest session failed, resyncing", e)
                        probe.resync(0)
                    }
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
        val sessionProgress = WriteProgress(s).also { progress = it }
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
        try {
            sessionProgress.sinceNs = System.nanoTime()
            XrayWire.write(out, XrayWire.CLIENT_HELLO, hello)
            out.flush()
        } finally {
            sessionProgress.sinceNs = 0
        }
        val input = BufferedInputStream(s.getInputStream())
        val serverHello = XrayWire.read(input, XrayWire.SERVER_HELLO, ServerHello.parser())
        if (serverHello.protocolVersion != XrayWire.INGEST_PROTOCOL_VERSION) {
            throw IOException("Unsupported xray ingest protocol version ${serverHello.protocolVersion}")
        }
        s.soTimeout = 0
        val backendGone = watchForClose(input)

        val catchUp = probe.catchUp(serverHello.lastAckedSeq) ?: return
        write(out, sessionProgress, catchUp)
        logger.info(
            "xray probe attached to $host:$port as source ${serverHello.sourceId}" +
                if (catchUp.isEmpty()) ", replaying from seq ${serverHello.lastAckedSeq + 1}" else " with a snapshot"
        )
        attached.countDown()

        while (!closed && backendGone.count > 0) {
            val batch = probe.nextBatch(POLL_MS, BATCH_BYTES) ?: return
            if (batch.isNotEmpty()) write(out, sessionProgress, batch)
        }
        if (backendGone.count == 0L) throw IOException("xray backend closed the connection")
    }

    /**
     * Writes and flushes [envs]. The write deadline applies to progress: it restarts with every envelope,
     * so a large snapshot over a slow but healthy link is not cut off.
     *
     * An envelope over the ingest cap would make the backend drop the session, and would be replayed again
     * on every reconnect, so it is dropped. A dropped live envelope leaves a gap, so the probe resyncs.
     */
    private fun write(out: BufferedOutputStream, progress: WriteProgress, envs: List<Envelope>) {
        try {
            for ((i, env) in envs.withIndex()) {
                if (env.serializedSize > XrayWire.MAX_MESSAGE_SIZE) {
                    oversizedLog.warn("xray envelope of ${env.serializedSize} bytes is over the ingest cap, dropping it", null)
                    if (env.seq != 0L) {
                        // drops it and the rest of the batch, which is useless without it
                        probe.resync(envs.size - i)
                        break
                    }
                    probe.countDropped(1)
                    continue
                }
                progress.sinceNs = System.nanoTime()
                XrayWire.write(out, XrayWire.ENVELOPE, env)
            }
            progress.sinceNs = System.nanoTime()
            out.flush()
        } finally {
            progress.sinceNs = 0
        }
    }

    /**
     * A socket timeout only covers reads: a backend that stays connected but stops reading would block
     * a write forever. Closes the session's socket when a write makes no progress for [writeTimeout],
     * so the sink reconnects.
     */
    private fun watchWrites() {
        val timeoutNs = writeTimeout.toNanos()
        while (!closed) {
            try {
                sleep(minOf(writeTimeout.toMillis(), WATCHDOG_PERIOD_MS))
            } catch (e: InterruptedException) {
                return
            }
            try {
                val current = progress ?: continue
                val since = current.sinceNs
                if (since != 0L && System.nanoTime() - since > timeoutNs) {
                    logger.debug("xray ingest write made no progress for $writeTimeout, reconnecting")
                    current.socket.close()
                }
            } catch (e: Throwable) {
                // the write deadline must outlive any failure
                watchdogFailureLog.warn("xray ingest write watchdog failed", e)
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
        private const val WARN_INTERVAL_NS = 60_000_000_000L

        /** The process start time; `java.management` is missing on Android and some jlinked runtimes. */
        private fun processStartNs(): Long =
            try {
                ManagementFactory.getRuntimeMXBean().startTime * 1_000_000L
            } catch (e: LinkageError) {
                logger.debug("java.management is not available, using the sink start time as the process start time", e)
                System.currentTimeMillis() * 1_000_000L
            }
    }
}
