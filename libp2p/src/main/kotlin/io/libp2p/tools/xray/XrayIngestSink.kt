package io.libp2p.tools.xray

import com.google.protobuf.UnsafeByteOperations
import io.libp2p.core.PeerId
import io.libp2p.tools.xray.pb.XrayProto.ClientHello
import io.libp2p.tools.xray.pb.XrayProto.ServerHello
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Streams the probe envelopes to the xray backend ingest listener (`host:port`) over TCP
 * on a dedicated thread. Reconnects on failure and sends a full snapshot on every (re)connect.
 */
internal class XrayIngestSink(
    private val probe: XrayProbe,
    ingestAddress: String,
    private val localPeerId: PeerId,
    private val clientName: String
) : Thread("xray-ingest-sink") {

    private val address = InetSocketAddress(
        ingestAddress.substringBeforeLast(':'),
        ingestAddress.substringAfterLast(':').toInt()
    )
    private val bootId = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val startedAtNs = System.currentTimeMillis() * 1_000_000L
    val attached = CountDownLatch(1)

    @Volatile
    private var closed = false

    @Volatile
    private var socket: Socket? = null

    init {
        isDaemon = true
    }

    override fun run() {
        while (!closed) {
            try {
                Socket().use {
                    socket = it
                    session(it)
                }
            } catch (e: IOException) {
                if (!closed) logger.debug("xray ingest connection to $address failed: $e")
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
    }

    private fun session(s: Socket) {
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
        XrayWire.write(out, XrayWire.CLIENT_HELLO, hello)
        out.flush()
        val input = BufferedInputStream(s.getInputStream())
        val serverHello = XrayWire.read(input, XrayWire.SERVER_HELLO, ServerHello.parser())
        if (serverHello.protocolVersion != XrayWire.INGEST_PROTOCOL_VERSION) {
            throw IOException("Unsupported xray ingest protocol version ${serverHello.protocolVersion}")
        }
        s.soTimeout = 0
        val backendGone = watchForClose(input)

        probe.resetAndSnapshot().forEach { XrayWire.write(out, XrayWire.ENVELOPE, it) }
        out.flush()
        logger.info("xray probe attached to $address as source ${serverHello.sourceId}")
        attached.countDown()

        while (!closed && !probe.resyncRequested && backendGone.count > 0) {
            val env = probe.queue.poll(POLL_MS, TimeUnit.MILLISECONDS)
            if (env != null) XrayWire.write(out, XrayWire.ENVELOPE, env)
            if (probe.queue.isEmpty()) out.flush()
        }
        if (backendGone.count == 0L) throw IOException("xray backend closed the connection")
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

    fun close() {
        closed = true
        interrupt()
        socket?.close()
    }

    companion object {
        private val logger = LoggerFactory.getLogger(XrayIngestSink::class.java)
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val RECONNECT_DELAY_MS = 250L
        private const val POLL_MS = 100L
        private const val BUFFER_SIZE = 64 * 1024
    }
}
