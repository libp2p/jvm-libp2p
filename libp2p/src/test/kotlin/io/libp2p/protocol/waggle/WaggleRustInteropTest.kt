@file:Suppress("OPT_IN_IS_NOT_ENABLED") // OptIn is itself experimental in Kotlin 1.6
@file:OptIn(ExperimentalWaggleApi::class)

package io.libp2p.protocol.waggle

import io.libp2p.core.Connection
import io.libp2p.core.Host
import io.libp2p.core.PeerId
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.dsl.Builder
import io.libp2p.core.dsl.host
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.mux.StreamMuxerProtocol
import io.libp2p.etc.types.toHex
import io.libp2p.security.noise.NoiseXXSecureChannel
import io.libp2p.transport.quic.QuicTransport
import io.libp2p.transport.tcp.TcpTransport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Waggle against the Rust implementation Lighthouse runs (dknopik/waggle, pinned in
 * `src/test/rust/waggle-peer/Cargo.toml`).
 *
 * Runs only when WAGGLE_RUST_PEER names the peer's binary, and fails rather than skips when it
 * names no executable file:
 * ```
 * (cd libp2p/src/test/rust/waggle-peer && cargo build --release)
 * WAGGLE_RUST_PEER=$PWD/libp2p/src/test/rust/waggle-peer/target/release/waggle-peer \
 *   ./gradlew :libp2p:test --tests "io.libp2p.protocol.waggle.WaggleRustInteropTest" --rerun-tasks
 * ```
 * Keep `--rerun-tasks`: Gradle does not see WAGGLE_RUST_PEER, so without it a run with the
 * variable set can replay an earlier result in which these tests were skipped.
 */
@EnabledIfEnvironmentVariable(named = "WAGGLE_RUST_PEER", matches = ".+")
class WaggleRustInteropTest {
    private val topic = "/interop/topic".toByteArray()
    private val topicHex = hex(topic)
    private val rustPeers = ArrayList<RustPeer>()
    private val hosts = ArrayList<Host>()

    /** The Rust peer process: commands in, events out. See the binary's header for the protocol. */
    private class RustPeer(vararg args: String) {
        private val process = ProcessBuilder(listOf(System.getenv("WAGGLE_RUST_PEER")) + args)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        private val stdin = process.outputStream.bufferedWriter()
        private val unread = LinkedBlockingQueue<String>()

        /** Every event line read so far that no [expect] consumed. */
        val unmatched = CopyOnWriteArrayList<String>()
        val peerId: PeerId

        init {
            try {
                Thread { process.inputStream.bufferedReader().forEachLine { unread += it } }.also { it.isDaemon = true }.start()
                peerId = PeerId.fromBase58(expect("PEER ").split(" ")[1])
            } catch (e: Throwable) {
                // Not registered for cleanup yet: the constructor has not returned.
                process.destroyForcibly()
                throw e
            }
        }

        fun command(line: String) {
            stdin.write(line)
            stdin.newLine()
            stdin.flush()
        }

        /** Waits for an event line starting with [prefix] and consumes it. */
        fun expect(prefix: String): String {
            unmatched.firstOrNull { it.startsWith(prefix) }?.also {
                unmatched.remove(it)
                return it
            }
            val deadline = System.currentTimeMillis() + 10_000
            while (true) {
                val line = unread.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
                    ?: throw AssertionError("Rust peer printed no line starting with '$prefix'; unmatched: $unmatched")
                if (line.startsWith(prefix)) return line
                unmatched += line
            }
        }

        /** Moves everything printed so far into [unmatched]. */
        fun drain() {
            unread.drainTo(unmatched)
        }

        fun listenAddress(transport: String): Multiaddr {
            val prefix = if (transport == "quic") "LISTEN /ip4/127.0.0.1/udp/" else "LISTEN /ip4/127.0.0.1/tcp/"
            return Multiaddr(expect(prefix).split(" ")[1])
        }

        fun stop() {
            process.destroyForcibly()
        }
    }

    private class Message(val objectId: ByteArray, val metadata: ByteArray?, val pieces: ByteArray?)

    /** The jvm-libp2p side: a host that only dials. */
    private inner class Jvm(transport: String, config: WaggleConfig = WaggleConfig()) {
        val waggle = Waggle(config).also { waggles += it }
        val messages = CopyOnWriteArrayList<Message>()
        val subscribed = CopyOnWriteArrayList<PeerId>()
        val unsubscribed = CopyOnWriteArrayList<PeerId>()

        /** willRetry of every onStreamFailed, in order. */
        val streamFailures = CopyOnWriteArrayList<Boolean>()
        val host: Host

        init {
            waggle.addListener(object : WaggleEventListener {
                override fun onSubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {
                    subscribed += peer
                }

                override fun onUnsubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {
                    unsubscribed += peer
                }

                override fun onStreamFailed(peer: PeerId, connection: Connection, topic: ByteArray, cause: Throwable?, willRetry: Boolean) {
                    streamFailures += willRetry
                }
            })
            host = host(Builder.Defaults.None) {
                // The Rust peer is built with Ed25519 identities only.
                identity { random(KeyType.ED25519) }
                if (transport == "quic") {
                    // An ECDSA certificate key, as Teku configures it.
                    secureTransports { add { key, protocols -> QuicTransport.ECDSA(key, protocols) } }
                } else {
                    transports { add(::TcpTransport) }
                    secureChannels { add(::NoiseXXSecureChannel) }
                    muxers { add(StreamMuxerProtocol.getYamux()) }
                }
                protocols { add(waggle) }
            }
            hosts += host // before start, so cleanup reaches it even if starting fails
            host.start().get(5, TimeUnit.SECONDS)
        }

        fun subscribe() {
            waggle.subscribe(topic) { _, _, objectId, metadata, pieces -> messages += Message(objectId, metadata, pieces) }
                .get(5, TimeUnit.SECONDS)
        }

        fun send(to: RustPeer, objectId: Int, metadata: ByteArray?, pieces: ByteArray?): CompletableFuture<Unit> =
            waggle.send(topic, to.peerId, byteArrayOf(objectId.toByte()), metadata, pieces)
    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun checkPeerBinary() {
            val binary = File(System.getenv("WAGGLE_RUST_PEER"))
            check(binary.isFile && binary.canExecute()) { "WAGGLE_RUST_PEER names no executable file: $binary" }
        }
    }

    @AfterEach
    fun cleanup() {
        // Every element is stopped, whatever the others do; the first failure is rethrown at the
        // end with the rest suppressed.
        val failures = ArrayList<Throwable>()
        fun attempt(step: () -> Unit) {
            try {
                step()
            } catch (e: Throwable) {
                failures += e
            }
        }
        rustPeers.forEach { attempt { it.stop() } }
        waggles.forEach { attempt { it.close() } }
        hosts.forEach { attempt { it.stop().get(5, TimeUnit.SECONDS) } }
        failures.firstOrNull()?.also { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }

    private val waggles = CopyOnWriteArrayList<Waggle>()

    private fun rustPeer(vararg args: String) = RustPeer(*args).also { rustPeers += it }

    private fun hex(bytes: ByteArray) = "0x" + bytes.toHex()

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for: $what" }
            Thread.sleep(20)
        }
    }

    /** Both sides subscribed to [topic] over one connection, each seeing the other's subscription. */
    private fun connectAndSubscribeBoth(jvm: Jvm, rust: RustPeer, transport: String) {
        rust.command("SUB $topicHex")
        jvm.subscribe()
        jvm.host.network.connect(rust.peerId, rust.listenAddress(transport)).get(10, TimeUnit.SECONDS)
        rust.expect("SUBSCRIBED ${jvm.host.peerId}")
        rust.expect("OPENED $topicHex ${jvm.host.peerId}")
        waitFor("the Rust peer's subscription") { jvm.subscribed.size == 1 }
    }

    /** A pieces field that makes the ObjectPieces of a one-byte object id exactly [frameSize] bytes. */
    private fun piecesForFrameOf(frameSize: Int): ByteArray {
        // 3 bytes for the object id field; 1 tag byte and a 3-byte length for pieces of 16 KiB to 2 MiB.
        return ByteArray(frameSize - 7)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `messages flow both ways and keep absent and empty fields apart`(transport: String) {
        val rust = rustPeer()
        val jvm = Jvm(transport)
        connectAndSubscribeBoth(jvm, rust, transport)

        jvm.send(rust, 1, null, byteArrayOf(0xAA.toByte(), 0xBB.toByte())).get(5, TimeUnit.SECONDS)
        jvm.send(rust, 2, byteArrayOf(), null).get(5, TimeUnit.SECONDS)
        assertThat(rust.expect("PIECES").split(" ").drop(3)).containsExactly("0x01", "-", "0xaabb")
        assertThat(rust.expect("PIECES").split(" ").drop(3)).containsExactly("0x02", "0x", "-")

        rust.command("SEND ${jvm.host.peerId} $topicHex 0x03 0x0102 -")
        rust.command("SEND ${jvm.host.peerId} $topicHex 0x04 - 0x")
        rust.expect("SENT")
        rust.expect("SENT")
        waitFor("both frames from the Rust peer") { jvm.messages.size == 2 }
        assertThat(jvm.messages[0].objectId).containsExactly(3)
        assertThat(jvm.messages[0].metadata).containsExactly(1, 2)
        assertThat(jvm.messages[0].pieces).isNull()
        assertThat(jvm.messages[1].objectId).containsExactly(4)
        assertThat(jvm.messages[1].metadata).isNull()
        assertThat(jvm.messages[1].pieces).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `an idle or busy subscription is never ended by our side`(transport: String) {
        // Lighthouse drops a peer for good when its stream to that peer closes, and the Rust side takes
        // any byte or a half-close on a stream we opened as an unsubscribe.
        val rust = rustPeer()
        val jvm = Jvm(transport)
        connectAndSubscribeBoth(jvm, rust, transport)

        Thread.sleep(1500)
        val sends = (0 until 300).map { jvm.send(rust, it and 0x7F, null, ByteArray(2000)) }
        CompletableFuture.allOf(*sends.toTypedArray()).get(10, TimeUnit.SECONDS)
        val received = (0 until 300).map { rust.expect("PIECES").split(" ")[3] }
        Thread.sleep(1500)
        rust.drain()

        // In order, and neither direction's stream ended.
        assertThat(received).isEqualTo((0 until 300).map { hex(byteArrayOf((it and 0x7F).toByte())) })
        assertThat(rust.unmatched).noneMatch { it.startsWith("CLOSED") || it.startsWith("UNSUBSCRIBED") }
        assertThat(jvm.unsubscribed).isEmpty()
        assertThat(jvm.streamFailures).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `the Rust peer unsubscribing ends its subscription only`(transport: String) {
        val rust = rustPeer()
        val jvm = Jvm(transport)
        connectAndSubscribeBoth(jvm, rust, transport)

        rust.command("UNSUB $topicHex")

        waitFor("the unsubscribe") { jvm.unsubscribed.size == 1 }
        val toRust = runCatching { jvm.send(rust, 1, null, byteArrayOf(1)).get(5, TimeUnit.SECONDS) }
        assertThat(toRust.exceptionOrNull()?.cause).isInstanceOf(PeerNotSubscribedException::class.java)
        // Our own subscription is untouched: the Rust peer can still send to us.
        rust.command("SEND ${jvm.host.peerId} $topicHex 0x05 - 0x01")
        rust.expect("SENT")
        waitFor("a frame on our subscription") { jvm.messages.size == 1 }
        assertThat(jvm.streamFailures).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `our unsubscribing ends our subscription only`(transport: String) {
        val rust = rustPeer()
        val jvm = Jvm(transport)
        connectAndSubscribeBoth(jvm, rust, transport)

        jvm.waggle.unsubscribe(topic).get(5, TimeUnit.SECONDS)

        rust.expect("UNSUBSCRIBED ${jvm.host.peerId}")
        rust.command("SEND ${jvm.host.peerId} $topicHex 0x05 - 0x01")
        rust.expect("SENDERR nosub")
        // The Rust peer's subscription is untouched: we can still send to it.
        jvm.send(rust, 6, null, byteArrayOf(1)).get(5, TimeUnit.SECONDS)
        assertThat(rust.expect("PIECES").split(" ")[3]).isEqualTo("0x06")
        rust.drain()
        assertThat(rust.unmatched).noneMatch { it.startsWith("CLOSED") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `a subscription the Rust peer ends is reopened`(transport: String) {
        val rust = rustPeer()
        val jvm = Jvm(transport, WaggleConfig(reopenInitialBackoff = Duration.ofMillis(100)))
        connectAndSubscribeBoth(jvm, rust, transport)

        // Dropping the sender is how an application on the Rust side ends a peer's subscription.
        rust.command("DROP ${jvm.host.peerId} $topicHex")

        rust.expect("UNSUBSCRIBED ${jvm.host.peerId}")
        waitFor("the stream failure") { jvm.streamFailures.isNotEmpty() }
        assertThat(jvm.streamFailures.first()).isTrue()
        rust.expect("SUBSCRIBED ${jvm.host.peerId}")
        rust.command("SEND ${jvm.host.peerId} $topicHex 0x07 - 0x01")
        rust.expect("SENT")
        waitFor("a frame on the reopened subscription") { jvm.messages.size == 1 }
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `a frame at the size limit passes in both directions`(transport: String) {
        // The limit Lighthouse sets on mainnet for the aggregate topic.
        val limit = 28_211
        val rust = rustPeer(limit.toString())
        val jvm = Jvm(transport, WaggleConfig(maxFrameSize = limit))
        connectAndSubscribeBoth(jvm, rust, transport)
        val pieces = piecesForFrameOf(limit)

        jvm.send(rust, 1, null, pieces).get(5, TimeUnit.SECONDS)
        assertThat(rust.expect("PIECES").split(" ")[5]).isEqualTo(hex(pieces))

        rust.command("SEND ${jvm.host.peerId} $topicHex 0x02 - ${hex(pieces)}")
        rust.expect("SENT")
        waitFor("the frame from the Rust peer") { jvm.messages.size == 1 }
        assertThat(jvm.messages[0].pieces).isEqualTo(pieces)

        val oneOver = runCatching { jvm.send(rust, 3, null, piecesForFrameOf(limit + 1)).get(5, TimeUnit.SECONDS) }
        assertThat(oneOver.exceptionOrNull()?.cause).isInstanceOf(IllegalArgumentException::class.java)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tcp", "quic"])
    fun `a frame over the Rust peer's limit ends its subscription`(transport: String) {
        val limit = 28_211
        val rust = rustPeer(limit.toString())
        val jvm = Jvm(transport)
        connectAndSubscribeBoth(jvm, rust, transport)

        // On QUIC the Rust peer stops reading mid-frame and the write itself fails; a muxer has
        // already buffered the frame by then.
        runCatching { jvm.send(rust, 1, null, piecesForFrameOf(limit + 1)).get(5, TimeUnit.SECONDS) }

        rust.expect("CLOSED $topicHex ${jvm.host.peerId}")
        waitFor("the unsubscribe") { jvm.unsubscribed.size == 1 }
        val next = runCatching { jvm.send(rust, 2, null, byteArrayOf(1)).get(5, TimeUnit.SECONDS) }
        assertThat(next.exceptionOrNull()?.cause).isInstanceOf(PeerNotSubscribedException::class.java)
    }
}
