@file:Suppress("OPT_IN_IS_NOT_ENABLED") // OptIn is itself experimental in Kotlin 1.6
@file:OptIn(ExperimentalWaggleApi::class)

package io.libp2p.protocol.waggle

import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import io.libp2p.core.Connection
import io.libp2p.core.ConnectionClosedException
import io.libp2p.core.NoSuchRemoteProtocolException
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.dsl.Builder
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.mux.StreamMuxer
import io.libp2p.core.security.SecureChannel
import io.libp2p.etc.util.netty.protobuf.LimitedProtobufVarint32FrameDecoder
import io.libp2p.protocol.Identify
import io.libp2p.protocol.waggle.pb.WaggleRpc.ObjectPieces
import io.libp2p.protocol.waggle.pb.WaggleRpc.TopicSubscription
import io.libp2p.tools.HostFactory
import io.libp2p.tools.TestHost
import io.libp2p.transport.implementation.P2PChannelOverNetty
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.ByteBufOutputStream
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.protobuf.ProtobufDecoder
import io.netty.util.ReferenceCountUtil
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WaggleTest {
    private val topic = "test-topic".toByteArray()
    private val hostFactory = HostFactory().also { it.muxLogLevel = null }

    /**
     * Every host gets the next port of one counter shared by all tests. HostFactory alone starts
     * each test at a random port, and with this many tests one would sooner or later land on a
     * port an earlier test has just released, which the OS may refuse for a while.
     */
    private fun createHost(): TestHost {
        hostFactory.tcpPort = nextPort.getAndIncrement()
        return hostFactory.createHost()
    }

    companion object {
        /** Below the macOS and Linux ephemeral port ranges. */
        private val nextPort = AtomicInteger(20_000 + Random().nextInt(10_000))
    }

    private data class StreamFailure(val cause: Throwable?, val willRetry: Boolean)

    private class Message(val peer: PeerId, val objectId: ByteArray, val metadata: ByteArray?, val pieces: ByteArray?)

    private val waggles = CopyOnWriteArrayList<Waggle>()

    private inner class Node(
        config: WaggleConfig = WaggleConfig(),
        executor: ScheduledExecutorService? = null,
        /** Registered before the recording listener below. */
        firstListener: WaggleEventListener? = null,
        hostModifier: Builder.() -> Unit = {}
    ) {
        val waggle = (if (executor == null) Waggle(config) else Waggle(config, executor)).also { waggles += it }
        val messages = CopyOnWriteArrayList<Message>()
        val subscribedPeers = CopyOnWriteArrayList<PeerId>()
        val unsubscribedPeers = CopyOnWriteArrayList<PeerId>()

        /** Every onStreamFailed, in order, recorded as one event per callback. */
        val failureEvents = CopyOnWriteArrayList<StreamFailure>()

        /** willRetry of every onStreamFailed, in order. */
        val streamFailures: List<Boolean> get() = failureEvents.map { it.willRetry }

        /** cause of every onStreamFailed, in order. */
        val streamFailureCauses: List<Throwable?> get() = failureEvents.map { it.cause }
        val host: TestHost

        init {
            firstListener?.also { waggle.addListener(it) }
            waggle.addListener(object : WaggleEventListener {
                override fun onSubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {
                    subscribedPeers += peer
                }

                override fun onUnsubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {
                    unsubscribedPeers += peer
                }

                override fun onStreamFailed(peer: PeerId, connection: Connection, topic: ByteArray, cause: Throwable?, willRetry: Boolean) {
                    failureEvents += StreamFailure(cause, willRetry)
                }
            })
            hostFactory.protocols = listOf<ProtocolBinding<Any>>(Identify(), waggle)
            hostFactory.hostBuilderModifier = hostModifier
            host = createHost()
            hostFactory.hostBuilderModifier = {}
        }

        val peerId: PeerId get() = host.peerId

        fun connect(other: Node): Connection =
            host.host.network.connect(other.host.peerId, other.host.listenAddress).get(5, TimeUnit.SECONDS)

        /** Network.connect reuses an existing connection, so a second one is dialed via the transport. */
        fun dialAdditionalConnection(other: Node): Connection {
            val network = host.host.network
            val addr = other.host.listenAddress.withP2P(other.host.peerId)
            val transport = network.transports.first { it.handles(addr) }
            val conn = transport.dial(addr, network.connectionHandler).get(5, TimeUnit.SECONDS)
            waitFor("second connection") {
                other.host.host.network.connections.count { it.secureSession().remoteId == host.peerId } == 2
            }
            return conn
        }

        /** [onMessage] runs on the event thread before each message is recorded. */
        fun subscribe(t: ByteArray = topic, onMessage: () -> Unit = {}) {
            waggle.subscribe(t) { peer, _, objectId, metadata, pieces ->
                onMessage()
                messages += Message(peer, objectId, metadata, pieces)
            }.get(5, TimeUnit.SECONDS)
        }

        fun send(to: Node, objectId: Int, metadata: ByteArray?, pieces: ByteArray?, t: ByteArray = topic) {
            waggle.send(t, to.peerId, byteArrayOf(objectId.toByte()), metadata, pieces).get(5, TimeUnit.SECONDS)
        }

        /**
         * Opens a /waggle/1.0 stream to [other] and says nothing on it. Through the connection's muxer,
         * not ProtocolBinding.dial: that would pick our own Waggle binding, which closes the stream.
         */
        fun openSilentStream(other: Node, connection: Connection = connect(other)): Stream {
            val silent = ProtocolBinding.createSimple(WAGGLE_PROTOCOL_ID) { ch -> CompletableFuture.completedFuture(ch as Stream) }
            return connection.muxerSession().createStream(silent).controller.get(5, TimeUnit.SECONDS)
        }

        /** Opens a raw /waggle/1.0 stream to [other], subscribes to [t] on it, and closes our write side. */
        fun subscribeAndHalfClose(other: Node, t: ByteArray): Stream {
            val stream = openSilentStream(other)
            writeRawHandshake(stream, t)
            stream.closeWrite()
            return stream
        }

        /** Writes a TopicSubscription for [t], framed, on a raw stream. */
        fun writeRawHandshake(stream: Stream, t: ByteArray) {
            val handshake = TopicSubscription.newBuilder().setTopicID(ByteString.copyFrom(t)).build().toByteArray()
            val frame = Unpooled.buffer().also {
                CodedOutputStream.newInstance(ByteBufOutputStream(it)).apply {
                    writeUInt32NoTag(handshake.size)
                    flush()
                }
                it.writeBytes(handshake)
            }
            stream.writeAndFlush(frame)
        }

        fun trySend(to: PeerId, pieces: ByteArray): Throwable? =
            runCatching { waggle.send(topic, to, byteArrayOf(1), null, pieces).get(5, TimeUnit.SECONDS) }
                .exceptionOrNull()?.cause
    }

    /**
     * Once armed, holds unread whatever the remote sends on each stream it opens to this host, so
     * multistream negotiation on it cannot finish until [release].
     */
    private class NegotiationHold {
        private val armed = AtomicBoolean(false)
        private val released = CompletableFuture<Unit>()
        val heldStreams = AtomicInteger()

        val modifier: Builder.() -> Unit = {
            debug {
                streamPreHandler.addHandler { stream ->
                    if (armed.get() && !released.isDone && !stream.isInitiator) {
                        heldStreams.incrementAndGet()
                        (stream as P2PChannelOverNetty).nettyChannel.pipeline().addFirst(HoldReads(released))
                    }
                }
            }
        }

        fun arm() = armed.set(true)

        fun release() = released.complete(Unit)

        private class HoldReads(private val released: CompletableFuture<Unit>) : ChannelInboundHandlerAdapter() {
            /** Both only touched on the stream's Netty thread. */
            private val held = ArrayList<Any>()
            private var open = false

            override fun handlerAdded(ctx: ChannelHandlerContext) {
                released.thenRun {
                    ctx.executor().execute {
                        open = true
                        // A stream closed meanwhile takes nothing more.
                        if (ctx.channel().isActive) held.forEach { ctx.fireChannelRead(it) } else held.forEach { ReferenceCountUtil.release(it) }
                        held.clear()
                    }
                }
            }

            override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                if (open) ctx.fireChannelRead(msg) else held += msg
            }
        }
    }

    @AfterEach
    fun cleanup() {
        // First, so that a test which failed while holding an event thread does not leak it.
        executors.forEach { it.shutdownNow() }
        waggles.forEach { it.close() }
        hostFactory.shutdown()
    }

    private val executors = CopyOnWriteArrayList<ScheduledExecutorService>()

    /** An executor shut down after the test, whatever its outcome. */
    private fun <T : ScheduledExecutorService> eventThread(executor: T): T = executor.also { executors += it }

    private fun eventThread() = eventThread(Executors.newSingleThreadScheduledExecutor())

    /**
     * Runs [block] while [connection]'s Netty event loop is blocked, so no write on the connection or
     * its streams can complete (and release its send budget) until [block] returns.
     */
    private fun <T> withNettyLoopHeld(connection: Connection, block: () -> T): T {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        (connection as P2PChannelOverNetty).nettyChannel.eventLoop().execute {
            held.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        check(held.await(5, TimeUnit.SECONDS)) { "Netty event loop not held" }
        try {
            return block()
        } finally {
            release.countDown()
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for: $what" }
            Thread.sleep(20)
        }
    }

    private fun subscribeBoth(a: Node, b: Node) {
        a.subscribe()
        b.subscribe()
        waitFor("mutual subscription") { a.subscribedPeers.size == 1 && b.subscribedPeers.size == 1 }
    }

    @Test
    fun `messages flow both ways and keep absent and empty fields apart`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        // The future completes once the frame is written.
        a.send(b, 1, byteArrayOf(), null)
        a.send(b, 1, null, byteArrayOf(7, 8))
        b.send(a, 2, byteArrayOf(3), byteArrayOf(4))

        waitFor("b got both frames") { b.messages.size == 2 }
        assertThat(b.messages[0].peer).isEqualTo(a.peerId)
        assertThat(b.messages[0].objectId).containsExactly(1)
        assertThat(b.messages[0].metadata).isEmpty()
        assertThat(b.messages[0].pieces).isNull()
        assertThat(b.messages[1].metadata).isNull()
        assertThat(b.messages[1].pieces).containsExactly(7, 8)

        waitFor("a got its frame") { a.messages.size == 1 }
        assertThat(a.messages[0].objectId).containsExactly(2)
        assertThat(a.messages[0].metadata).containsExactly(3)
        assertThat(a.messages[0].pieces).containsExactly(4)

        // Nothing is answered or forwarded on the application's behalf.
        Thread.sleep(200)
        assertThat(a.messages).hasSize(1)
        assertThat(b.messages).hasSize(2)
    }

    @Test
    fun `messages to a peer arrive in the order they were sent`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        val sends = (0 until 200).map { a.waggle.send(topic, b.peerId, byteArrayOf(it.toByte()), null, ByteArray(1000)) }
        CompletableFuture.allOf(*sends.toTypedArray()).get(5, TimeUnit.SECONDS)

        waitFor("all delivered") { b.messages.size == 200 }
        assertThat(b.messages.map { it.objectId[0] }).isEqualTo((0 until 200).map { it.toByte() })
    }

    @Test
    fun `a node can send on a topic it does not follow`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        b.subscribe()
        waitFor("a sees b's subscription") { a.subscribedPeers.size == 1 }
        assertThat(a.waggle.subscribers(topic).get()).containsExactly(b.peerId)

        a.send(b, 9, null, byteArrayOf(9))

        waitFor("b got the frame") { b.messages.size == 1 }
    }

    @Test
    fun `sending to a peer that is not subscribed fails`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        a.subscribe()
        waitFor("b sees a's subscription") { b.subscribedPeers.size == 1 }

        // b follows nothing, and a stranger is not even connected.
        assertThat(a.trySend(b.peerId, byteArrayOf(1))).isInstanceOf(PeerNotSubscribedException::class.java)
        assertThat(a.trySend(PeerId.random(), byteArrayOf(1))).isInstanceOf(PeerNotSubscribedException::class.java)
    }

    @Test
    fun `subscribing twice to a topic fails`() {
        val a = Node()
        a.subscribe()

        val second = runCatching { a.subscribe() }.exceptionOrNull()?.cause

        assertThat(second).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `unsubscribing closes the stream and only that direction`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        b.waggle.unsubscribe(topic).get()

        waitFor("a sees b unsubscribe") { a.unsubscribedPeers.size == 1 }
        assertThat(a.waggle.subscribers(topic).get()).isEmpty()
        // b still serves a: a's own subscription stream is untouched.
        assertThat(b.waggle.subscribers(topic).get()).containsExactly(a.peerId)
        b.send(a, 1, null, byteArrayOf(1))
        waitFor("a still receives") { a.messages.size == 1 }
        // An unsubscribe is our own doing, not a stream failure.
        assertThat(b.streamFailures).isEmpty()
        assertThat(a.streamFailures).isEmpty()
    }

    @Test
    fun `a subscription the remote closed is reopened after a backoff`() {
        val accept = AtomicBoolean(false)
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(50)))
        val b = Node(WaggleConfig(topicFilter = { accept.get() }))
        a.connect(b)
        a.subscribe()

        waitFor("first rejection") { a.streamFailures.isNotEmpty() }
        assertThat(a.streamFailures.first()).isTrue()
        assertThat(b.subscribedPeers).isEmpty()

        accept.set(true)
        waitFor("subscription after retry") { b.subscribedPeers.size == 1 }
        b.send(a, 4, null, byteArrayOf(4))
        waitFor("delivery on the reopened stream") { a.messages.size == 1 }
    }

    @Test
    fun `a subscription stream the remote stops writing on is treated as closed`() {
        // A peer that accepts the stream and only closes its write side. This is how a QUIC stream
        // the remote dropped looks to us, where a muxer would have reset it.
        val halfCloser = ProtocolBinding.createSimple(WAGGLE_PROTOCOL_ID) { ch ->
            (ch as Stream).closeWrite()
            CompletableFuture.completedFuture(Unit)
        }
        hostFactory.protocols = listOf<ProtocolBinding<Any>>(Identify(), halfCloser)
        val remote = createHost()
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(10), maxReopenAttempts = 1))
        a.host.host.network.connect(remote.peerId, remote.listenAddress).get(5, TimeUnit.SECONDS)

        a.subscribe()

        // Reported, reopened once, and given up on: the stream is not left half-open.
        waitFor("gave up") { a.streamFailures.lastOrNull() == false }
        assertThat(a.streamFailures).containsExactly(true, false)
    }

    @Test
    fun `reopening gives up after the configured attempts`() {
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(10), maxReopenAttempts = 2))
        val b = Node(WaggleConfig(topicFilter = { false }))
        a.connect(b)
        a.subscribe()

        waitFor("gave up") { a.streamFailures.lastOrNull() == false }
        // The first open plus two retries, the last one reported as final.
        assertThat(a.streamFailures).containsExactly(true, true, false)
        Thread.sleep(200)
        assertThat(a.streamFailures).hasSize(3)
    }

    @Test
    fun `subscribing again after an unsubscribe starts the reopen attempts afresh`() {
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(10), maxReopenAttempts = 1))
        val b = Node(WaggleConfig(topicFilter = { false }))
        a.connect(b)
        a.subscribe()
        waitFor("gave up") { a.streamFailures.lastOrNull() == false }
        assertThat(a.streamFailures).containsExactly(true, false)

        a.waggle.unsubscribe(topic).get(5, TimeUnit.SECONDS)
        a.subscribe()

        // Rejected again, and retried again rather than given up on at once.
        waitFor("rejected after subscribing again") { a.streamFailures.size >= 3 }
        assertThat(a.streamFailures[2]).isTrue()
    }

    @Test
    fun `two connections to a peer carry one subscription which survives closing its connection`() {
        val a = Node()
        val b = Node()
        val first = a.connect(b)
        val second = a.dialAdditionalConnection(b)
        subscribeBoth(a, b)
        Thread.sleep(300)
        // One subscription each way, despite two connections.
        assertThat(a.subscribedPeers).hasSize(1)
        assertThat(b.subscribedPeers).hasSize(1)

        // Close the connection the subscriptions are on: they move to the other one.
        first.close().get(5, TimeUnit.SECONDS)
        waitFor("resubscribed on the remaining connection") { a.subscribedPeers.size == 2 && b.subscribedPeers.size == 2 }
        assertThat(second.closeFuture().isDone).isFalse()

        b.send(a, 2, null, byteArrayOf(2))
        waitFor("delivery after failover") { a.messages.size == 1 }
    }

    @Test
    fun `an inbound stream that never sends its handshake is closed`() {
        val a = Node()
        val b = Node(WaggleConfig(handshakeTimeout = Duration.ofSeconds(3)))
        a.connect(b)
        // Open a /waggle/1.0 stream to b and say nothing. Still open well before the deadline: b,
        // not a, closes it, and not at once.
        val stream = a.openSilentStream(b)
        Thread.sleep(200)
        assertThat(stream.closeFuture().isDone).isFalse()

        waitFor("silent stream closed") { stream.closeFuture().isDone }
        assertThat(b.subscribedPeers).isEmpty()
    }

    @Test
    fun `a frame larger than the limit is refused and not sent`() {
        val a = Node(WaggleConfig(maxFrameSize = 16))
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        // 13 bytes of pieces plus tag and length, on top of the 3 bytes of the object id: 18 bytes.
        assertThat(a.trySend(b.peerId, ByteArray(13))).isInstanceOf(IllegalArgumentException::class.java)
        // 11 bytes of pieces make exactly 16.
        assertThat(a.trySend(b.peerId, ByteArray(11))).isNull()

        waitFor("the frame at the limit arrives") { b.messages.size == 1 }
        Thread.sleep(200)
        assertThat(b.messages).hasSize(1)
    }

    @Test
    fun `a full connection queue refuses the send`() {
        val a = Node(WaggleConfig(maxQueuedMessagesPerConnection = 1))
        val b = Node()
        val connection = a.connect(b)
        subscribeBoth(a, b)

        // The first write releases its slot on the connection's Netty thread once it completes, so
        // hold that thread until the second send has been refused.
        val first = withNettyLoopHeld(connection) {
            val first = a.waggle.send(topic, b.peerId, byteArrayOf(1), null, byteArrayOf(1))
            val second = a.waggle.send(topic, b.peerId, byteArrayOf(2), null, byteArrayOf(2))
            assertThat(runCatching { second.get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause)
                .isInstanceOf(QueueFullException::class.java)
            first
        }

        first.get(5, TimeUnit.SECONDS)
        waitFor("the first message arrives") { b.messages.size == 1 }
        Thread.sleep(200)
        assertThat(b.messages.map { it.objectId[0] }).containsExactly(1)
    }

    @Test
    fun `a full connection byte budget refuses the send`() {
        // Room for one 55-byte frame, not two.
        val a = Node(WaggleConfig(maxFrameSize = 100, maxQueuedBytesPerConnection = 100))
        val b = Node()
        val connection = a.connect(b)
        subscribeBoth(a, b)

        // As above: hold the Netty thread that would release the first write's bytes.
        val first = withNettyLoopHeld(connection) {
            val first = a.waggle.send(topic, b.peerId, byteArrayOf(1), null, ByteArray(50))
            val second = a.waggle.send(topic, b.peerId, byteArrayOf(2), null, ByteArray(50))
            assertThat(runCatching { second.get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause)
                .isInstanceOf(QueueFullException::class.java)
            first
        }

        first.get(5, TimeUnit.SECONDS)
        waitFor("the first message arrives") { b.messages.size == 1 }
    }

    @Test
    fun `a write that fails frees its slot in the connection budget`() {
        // Room for one message only: a leaked slot would refuse every later send on the connection.
        val a = Node(WaggleConfig(maxQueuedMessagesPerConnection = 1, reopenInitialBackoff = Duration.ofMillis(50)))
        val b = Node()
        val connection = a.connect(b)
        subscribeBoth(a, b)
        val sendStream = a.host.host.streams.single { !it.isInitiator && it.getProtocol().getNow(null) == WAGGLE_PROTOCOL_ID }

        // With the connection's Netty thread held, the stream's close is queued there first and
        // the send's write behind it: the write is issued, holds the one slot, and then fails.
        val failed = withNettyLoopHeld(connection) {
            sendStream.close()
            val failed = a.waggle.send(topic, b.peerId, byteArrayOf(1), null, byteArrayOf(1))
            val refused = a.waggle.send(topic, b.peerId, byteArrayOf(2), null, byteArrayOf(2))
            assertThat(runCatching { refused.get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause)
                .isInstanceOf(QueueFullException::class.java)
            failed
        }
        assertThat(runCatching { failed.get(5, TimeUnit.SECONDS) }.exceptionOrNull()).isInstanceOf(ExecutionException::class.java)

        // b reopens its subscription on the same connection, and the next send gets the slot.
        waitFor("b subscribed again") { a.subscribedPeers.size == 2 }
        a.send(b, 3, null, byteArrayOf(3))
        waitFor("b got the frame") { b.messages.map { it.objectId[0].toInt() } == listOf(3) }
    }

    @Test
    fun `an executor that refuses tasks does not break connection setup`() {
        // The Host calls every protocol's connection handler in turn; a throw would fail them all.
        val shutDown = Executors.newSingleThreadScheduledExecutor().also { it.shutdown() }
        val a = Node(executor = shutDown)
        val b = Node()

        a.connect(b)

        waitFor("b sees the connection") { b.host.host.network.connections.size == 1 }
    }

    @Test
    fun `a throwing listener neither stops the others nor the reopen and cannot corrupt the topic`() {
        // Scribbles over the topic it is given, then throws.
        val vandal = object : WaggleEventListener {
            override fun onStreamFailed(peer: PeerId, connection: Connection, topic: ByteArray, cause: Throwable?, willRetry: Boolean) {
                topic.fill(0)
                // An Error, not an Exception, as TODO() would throw.
                throw NotImplementedError("listener failure")
            }
        }
        val accept = AtomicBoolean(false)
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(50)), firstListener = vandal)
        val b = Node(
            WaggleConfig(
                topicFilter = { t ->
                    val ok = accept.get()
                    t.fill(0)
                    ok
                }
            )
        )
        a.connect(b)
        a.subscribe()

        waitFor("the recording listener saw the rejection") { a.streamFailures.isNotEmpty() }
        accept.set(true)
        waitFor("subscription after retry") { b.subscribedPeers.size == 1 }
        assertThat(b.waggle.subscribers(topic).get(5, TimeUnit.SECONDS)).containsExactly(a.peerId)
        b.send(a, 4, null, byteArrayOf(4))
        waitFor("delivery on the reopened stream") { a.messages.size == 1 }
    }

    @Test
    fun `handshake timers do not outlive their stream`() {
        val a = Node()
        val b = Node(WaggleConfig(handshakeTimeout = Duration.ofHours(1)))
        val timers = CopyOnWriteArrayList<java.util.concurrent.Future<*>>()
        b.waggle.testHooks.handshakeTimeoutScheduled = { timers += it }
        a.connect(b)

        // One stream completes its handshake, another closes before sending one.
        a.subscribe()
        waitFor("b sees a's subscription") { b.subscribedPeers.size == 1 }
        a.openSilentStream(b).close()

        // Both timers, due in an hour, are cancelled rather than left on the streams' event loop.
        waitFor("two timers") { timers.size == 2 }
        waitFor("both cancelled") { timers.all { it.isCancelled } }
    }

    @Test
    fun `closing releases every stream and refuses further calls`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        a.waggle.close()
        a.waggle.close()

        // Both directions end: a's subscription with b and b's with a.
        waitFor("b sees a unsubscribe") { b.unsubscribedPeers.size == 1 }
        waitFor("b's subscription stream closed") { b.streamFailures.isNotEmpty() }
        assertThat(runCatching { a.waggle.subscribers(topic).get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause)
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(a.trySend(b.peerId, byteArrayOf(1))).isInstanceOf(IllegalStateException::class.java)
        // Closed comes first, before the size check.
        assertThat(a.trySend(b.peerId, ByteArray(100_000))).isInstanceOf(IllegalStateException::class.java)
        // An executor the application passed in is the application's to shut down.
        assertThat(eventThread.isShutdown).isFalse()
    }

    @Test
    fun `a full inbound queue closes the subscription stream and reopens it later`() {
        val a = Node()
        val b = Node(WaggleConfig(maxInboundMessagesPerConnection = 2, reopenInitialBackoff = Duration.ofMillis(50)))
        a.connect(b)
        // b's handler stalls, so whatever a sends piles up between b's stream and its handler.
        // Bounded, and released in finally: b's event thread is Waggle's own, which teardown only
        // shuts down gracefully, so a failed assertion would otherwise leave it waiting for good.
        val release = CountDownLatch(1)
        b.subscribe { release.await(10, TimeUnit.SECONDS) }
        try {
            waitFor("a sees b's subscription") { a.subscribedPeers.size == 1 }

            repeat(10) { a.waggle.send(topic, b.peerId, byteArrayOf(it.toByte()), null, byteArrayOf(1)) }

            // The third message does not fit: b closes the stream at once, without waiting for its handler.
            waitFor("a sees b drop the subscription") { a.unsubscribedPeers.size == 1 }
        } finally {
            release.countDown()
        }
        waitFor("b reports the overflow") { b.failureEvents.isNotEmpty() }
        val failure = b.failureEvents.first()
        assertThat(failure.cause).isInstanceOf(InboundQueueFullException::class.java)
        assertThat(failure.willRetry).isTrue()
        // Only what fit reached the handler.
        assertThat(b.messages.map { it.objectId[0] }).containsExactly(0, 1)

        waitFor("b subscribed again") { a.subscribedPeers.size == 2 }
        a.send(b, 42, null, byteArrayOf(1))
        waitFor("delivery on the reopened stream") { b.messages.size == 3 }
    }

    @Test
    fun `buffers handed to the API can be reused as soon as the call returns`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        b.subscribe()
        waitFor("a sees b's subscription") { a.subscribedPeers.size == 1 }

        // a's event thread is held, so the calls below only run after the caller scribbled over
        // its buffers.
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val topicBuffer = topic.copyOf()
        val objectId = byteArrayOf(1)
        val pieces = byteArrayOf(2, 3)
        val sent = a.waggle.send(topicBuffer, b.peerId, objectId, null, pieces)
        val subscribeTopic = topic.copyOf()
        val subscribed = a.waggle.subscribe(subscribeTopic) { _, _, _, _, _ -> }
        listOf(topicBuffer, objectId, pieces, subscribeTopic).forEach { it.fill(0) }
        release.countDown()

        sent.get(5, TimeUnit.SECONDS)
        subscribed.get(5, TimeUnit.SECONDS)
        waitFor("b got the frame") { b.messages.size == 1 }
        assertThat(b.messages[0].objectId).containsExactly(1)
        assertThat(b.messages[0].pieces).containsExactly(2, 3)
        waitFor("a subscribed to the original topic") { b.waggle.subscribers(topic).get(5, TimeUnit.SECONDS) == setOf(a.peerId) }
    }

    @Test
    fun `a stream that closed while its handshake waited for the event thread is never announced`() {
        val eventThread = eventThread()
        val a = Node()
        val b = Node(WaggleConfig(handshakeTimeout = Duration.ofMinutes(1)), eventThread)
        val timers = CopyOnWriteArrayList<java.util.concurrent.Future<*>>()
        b.waggle.testHooks.handshakeTimeoutScheduled = { timers += it }
        a.connect(b)

        // b's event thread is held while one admitted stream sends its handshake, which b reads and
        // queues, and then closes.
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        try {
            val stream = a.openSilentStream(b)
            a.writeRawHandshake(stream, topic)
            waitFor("b queued the handshake") { timers.size == 1 && timers[0].isCancelled }
            stream.close()
            waitFor("b's side closed") {
                b.host.host.streams.none { !it.isInitiator && it.getProtocol().getNow(null) == WAGGLE_PROTOCOL_ID }
            }
        } finally {
            release.countDown()
        }

        // Behind the queued handshake on the event thread.
        b.waggle.subscribers(topic).get(5, TimeUnit.SECONDS)
        Thread.sleep(200)
        assertThat(b.subscribedPeers).isEmpty()
        assertThat(b.unsubscribedPeers).isEmpty()
    }

    @Test
    fun `closing stops the event thread Waggle created without waiting for its timers`() {
        val a = Node()
        // A timer due in an hour that close() does not cancel itself: only the executor's shutdown
        // policy can drop it.
        a.waggle.executor.schedule({}, 1, TimeUnit.HOURS)

        a.waggle.close()

        waitFor("a's event thread stopped") { a.waggle.executor.isTerminated }
    }

    @Test
    fun `a config that could not work is refused`() {
        val invalid = listOf<() -> WaggleConfig>(
            { WaggleConfig(maxFrameSize = 0) },
            { WaggleConfig(maxQueuedMessagesPerConnection = 0) },
            // A frame at the limit would never fit the budget.
            { WaggleConfig(maxFrameSize = 2000, maxQueuedBytesPerConnection = 1999) },
            { WaggleConfig(maxInboundMessagesPerConnection = 0) },
            { WaggleConfig(maxFrameSize = 2000, maxInboundBytesPerConnection = 1999) },
            { WaggleConfig(maxInboundStreamsPerConnection = 0) },
            { WaggleConfig(maxTopicIdSize = 0) },
            { WaggleConfig(handshakeTimeout = Duration.ZERO) },
            { WaggleConfig(reopenInitialBackoff = Duration.ZERO) },
            // Under a millisecond, which would round to no delay at all.
            { WaggleConfig(handshakeTimeout = Duration.ofNanos(999_999)) },
            { WaggleConfig(reopenInitialBackoff = Duration.ofNanos(999_999)) },
            { WaggleConfig(reopenInitialBackoff = Duration.ofSeconds(2), reopenMaxBackoff = Duration.ofSeconds(1)) },
            { WaggleConfig(maxReopenAttempts = -1) },
            { WaggleConfig(maxPendingSends = 0) },
            { WaggleConfig(maxPendingHandshakes = 0) },
            { WaggleConfig(maxFrameSize = 2000, maxPendingSendBytes = 1999) },
            // Durations long enough to overflow the backoff maths or Duration.toMillis.
            { WaggleConfig(handshakeTimeout = Duration.ofDays(2)) },
            { WaggleConfig(reopenInitialBackoff = Duration.ofDays(2), reopenMaxBackoff = Duration.ofDays(2)) },
            { WaggleConfig(reopenMaxBackoff = Duration.ofSeconds(Long.MAX_VALUE)) }
        )
        invalid.forEach { assertThat(runCatching(it).exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java) }
        WaggleConfig(maxFrameSize = 2000, maxQueuedBytesPerConnection = 2000, maxInboundBytesPerConnection = 2000, maxReopenAttempts = 0)
    }

    @Test
    fun `a topic filter that throws rejects the subscription and frees its stream slot`() {
        val bad = "bad-topic".toByteArray()
        // One inbound stream at a time: a stream left open would block the next subscription.
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofHours(1), reopenMaxBackoff = Duration.ofHours(1)))
        val b = Node(
            WaggleConfig(
                maxInboundStreamsPerConnection = 1,
                topicFilter = { t ->
                    check(!t.contentEquals(bad)) { "filter failure" }
                    true
                }
            )
        )
        a.connect(b)

        a.subscribe(bad)
        waitFor("b closed the stream for the bad topic") { a.streamFailures.isNotEmpty() }
        a.subscribe()

        waitFor("b accepts the next subscription") { b.subscribedPeers.size == 1 }
    }

    @Test
    fun `a reopen the executor refuses is reported as final`() {
        // Runs tasks, but refuses every timer. execute() goes through schedule() with no delay.
        val refusesTimers = eventThread(
            object : ScheduledThreadPoolExecutor(1) {
                override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
                    if (delay > 0) throw RejectedExecutionException("no timers") else super.schedule(command, delay, unit)

                override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
                    if (delay > 0) throw RejectedExecutionException("no timers") else super.schedule(callable, delay, unit)
            }
        )
        val a = Node(executor = refusesTimers)
        val b = Node(WaggleConfig(topicFilter = { false }))
        a.connect(b)
        a.subscribe()

        waitFor("a reports the rejection") { a.streamFailures.isNotEmpty() }
        assertThat(a.streamFailures).containsExactly(false)
    }

    @Test
    fun `reopen timers go with their connection and with close`() {
        val eventThread = eventThread(ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true })
        // a's reopen timers are due in an hour.
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofHours(1), reopenMaxBackoff = Duration.ofHours(1)), eventThread)
        val b = Node(WaggleConfig(topicFilter = { false }))

        a.connect(b)
        a.subscribe()
        waitFor("a's reopen is pending") { a.streamFailures.size == 1 && eventThread.queue.isNotEmpty() }
        a.host.host.network.connections.single().close().get(5, TimeUnit.SECONDS)
        waitFor("the timer went with the connection") { eventThread.queue.isEmpty() }

        a.connect(b)
        waitFor("a's reopen is pending again") { a.streamFailures.size == 2 && eventThread.queue.isNotEmpty() }
        a.waggle.close()
        waitFor("the timer went with close") { eventThread.queue.isEmpty() }
    }

    @Test
    fun `the inbound stream cap and handshake deadline hold while the event thread is busy`() {
        val a = Node()
        // One remote for the cap, with a deadline far off, and one for the deadline.
        val capped = eventThread()
        val b = Node(WaggleConfig(maxInboundStreamsPerConnection = 2, handshakeTimeout = Duration.ofMinutes(1)), capped)
        val timed = eventThread()
        val c = Node(WaggleConfig(handshakeTimeout = Duration.ofMillis(300)), timed)
        a.connect(b)
        a.connect(c)

        // Both event threads stay held, as by a slow topic handler, for the whole test.
        val release = CountDownLatch(1)
        capped.execute { release.await() }
        timed.execute { release.await() }

        val toB = (1..5).map { a.openSilentStream(b) }
        waitFor("the streams over the cap closed") { toB.count { it.closeFuture().isDone } >= 3 }
        Thread.sleep(200)
        assertThat(toB.count { it.closeFuture().isDone }).isEqualTo(3)

        val toC = (1..2).map { a.openSilentStream(c) }
        waitFor("the silent streams closed at their handshake deadline") { toC.all { it.closeFuture().isDone } }
        release.countDown()
    }

    @Test
    fun `a frame read on a stream already replaced does not reach the new subscription`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        a.subscribe()
        waitFor("b sees a's subscription") { b.subscribedPeers.size == 1 }

        // With a's event thread held, a re-subscribes, then b sends on the old stream: that frame's
        // delivery task is queued behind the unsubscribe and the new subscribe.
        val queued = AtomicInteger()
        a.waggle.testHooks.frameQueued = { queued.incrementAndGet() }
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val received = CopyOnWriteArrayList<Int>()
        val resubscribed = try {
            a.waggle.unsubscribe(topic)
            val resubscribed = a.waggle.subscribe(topic) { _, _, objectId, _, _ -> received += objectId[0].toInt() }
            b.send(a, 1, null, byteArrayOf(1))
            // a has read the frame off the old stream and queued it, behind the calls above.
            waitFor("a queued the frame from the old stream") { queued.get() == 1 }
            resubscribed
        } finally {
            release.countDown()
        }
        resubscribed.get(5, TimeUnit.SECONDS)

        // Only what comes on the new stream reaches the new handler.
        waitFor("b sees the new subscription") { b.subscribedPeers.size == 2 }
        b.send(a, 2, null, byteArrayOf(2))
        waitFor("the new handler got a frame") { received.isNotEmpty() }
        Thread.sleep(200)
        assertThat(received).containsExactly(2)
        assertThat(a.messages).isEmpty()
    }

    @Test
    fun `a subscription stream that failed to open for another reason than the protocol is retried`() {
        // b resets every stream a opens, before multistream negotiation can finish.
        val resetting = AtomicBoolean(true)
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(50)))
        val b = Node(
            hostModifier = {
                debug { streamPreHandler.addHandler { stream -> if (resetting.get() && !stream.isInitiator) stream.close() } }
            }
        )
        a.connect(b)
        a.subscribe()

        waitFor("the failed open is reported") { a.streamFailures.isNotEmpty() }
        assertThat(a.streamFailures.first()).isTrue()
        // The same exception type a closing connection gives, which is why retrying keys off the
        // connection's state, not the exception.
        assertThat(a.streamFailureCauses.first()).isInstanceOf(ConnectionClosedException::class.java)
        resetting.set(false)
        waitFor("subscribed after a retry") { b.subscribedPeers.size == 1 }
    }

    @Test
    fun `a peer that does not speak Waggle is reported once and not retried`() {
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofMillis(10)))
        hostFactory.protocols = listOf<ProtocolBinding<Any>>(Identify())
        val other = createHost()
        a.host.host.network.connect(other.peerId, other.listenAddress).get(5, TimeUnit.SECONDS)

        a.subscribe()

        waitFor("reported") { a.streamFailures.isNotEmpty() }
        Thread.sleep(300)
        assertThat(a.streamFailures).containsExactly(false)
        assertThat(a.streamFailureCauses.single()).isInstanceOf(NoSuchRemoteProtocolException::class.java)
    }

    @Test
    fun `unsubscribing while the stream is still opening never sends the handshake`() {
        val hold = NegotiationHold()
        val a = Node()
        val b = Node(hostModifier = hold.modifier)
        val handshakes = AtomicInteger()
        a.waggle.testHooks.handshakeWritten = { handshakes.incrementAndGet() }
        a.connect(b)

        // b does not answer multistream until released, so the unsubscribe surely runs while the
        // stream negotiates.
        hold.arm()
        try {
            a.waggle.subscribe(topic) { _, _, _, _, _ -> }.get(5, TimeUnit.SECONDS)
            waitFor("b holds the stream") { hold.heldStreams.get() == 1 }
            a.waggle.unsubscribe(topic).get(5, TimeUnit.SECONDS)
        } finally {
            hold.release()
        }

        Thread.sleep(500)
        // a never wrote it, and b never saw it.
        assertThat(handshakes.get()).isZero()
        assertThat(b.subscribedPeers).isEmpty()
    }

    @Test
    fun `sends the event thread has not taken up yet are bounded and checked on the calling thread`() {
        val eventThread = eventThread()
        val a = Node(WaggleConfig(maxFrameSize = 100, maxPendingSends = 2), eventThread)
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val first = a.waggle.send(topic, b.peerId, byteArrayOf(1), null, byteArrayOf(1))
        val second = a.waggle.send(topic, b.peerId, byteArrayOf(2), null, byteArrayOf(2))
        // Both refused at once, while the event thread is still held.
        val third = a.waggle.send(topic, b.peerId, byteArrayOf(3), null, byteArrayOf(3))
        val oversized = a.waggle.send(topic, b.peerId, byteArrayOf(4), null, ByteArray(200))
        assertThat(runCatching { third.getNow(null) }.exceptionOrNull()?.cause).isInstanceOf(QueueFullException::class.java)
        assertThat(runCatching { oversized.getNow(null) }.exceptionOrNull()?.cause).isInstanceOf(IllegalArgumentException::class.java)
        release.countDown()

        first.get(5, TimeUnit.SECONDS)
        second.get(5, TimeUnit.SECONDS)
        // Taken up, so the room is back.
        a.send(b, 5, null, byteArrayOf(5))
        waitFor("b got three frames") { b.messages.size == 3 }
    }

    @Test
    fun `a send the executor refuses frees its pending slot`() {
        val shutDown = Executors.newSingleThreadScheduledExecutor().also { it.shutdown() }
        val a = Node(WaggleConfig(maxPendingSends = 1), shutDown)

        // With one slot, a leaked one would turn the second refusal into a QueueFullException.
        repeat(2) {
            assertThat(a.trySend(PeerId.random(), byteArrayOf(1))).isInstanceOf(RejectedExecutionException::class.java)
        }
    }

    @Test
    fun `the frame size is computed without overflow`() {
        // Matches what protobuf serializes.
        val msg = ObjectPieces.newBuilder()
            .setObjectID(ByteString.copyFrom(ByteArray(3)))
            .setPiecesMetadata(ByteString.copyFrom(ByteArray(200)))
            .setPieces(ByteString.copyFrom(ByteArray(70_000)))
            .build()
        assertThat(waggleFrameSize(3, 200, 70_000)).isEqualTo(msg.serializedSize.toLong())
        assertThat(waggleFrameSize(3, null, null)).isEqualTo(5L)
        // Two arrays near the Int limit add up past it without wrapping negative.
        assertThat(waggleFrameSize(1, Int.MAX_VALUE, Int.MAX_VALUE)).isGreaterThan(Int.MAX_VALUE.toLong() * 2)
    }

    @Test
    fun `closing the connection while a subscription stream negotiates reports nothing`() {
        val hold = NegotiationHold()
        val a = Node()
        val b = Node(hostModifier = hold.modifier)
        val conn = a.connect(b)
        waitFor("b sees the connection") { b.host.host.network.connections.size == 1 }

        // b does not answer multistream until released, so the connection surely closes while
        // the stream negotiates.
        hold.arm()
        try {
            a.waggle.subscribe(topic) { _, _, _, _, _ -> }.get(5, TimeUnit.SECONDS)
            waitFor("b holds the stream") { hold.heldStreams.get() == 1 }
            conn.close().get(5, TimeUnit.SECONDS)
        } finally {
            hold.release()
        }
        Thread.sleep(500)

        // The connection's close is handled before the stream's failure, which then finds the
        // connection gone: like every other stream of a closed connection, it is not reported.
        assertThat(a.streamFailures).isEmpty()
    }

    @Test
    fun `a send whose message cannot be built frees its pending slot`() {
        val a = Node(WaggleConfig(maxPendingSends = 1))
        a.waggle.testHooks.beforeSendBuild = { throw IllegalStateException("build failure") }

        assertThat(runCatching { a.waggle.send(topic, PeerId.random(), byteArrayOf(1), null, null) }.exceptionOrNull())
            .hasMessage("build failure")
        a.waggle.testHooks.beforeSendBuild = null

        // With one slot, a leaked one would turn this into a QueueFullException.
        assertThat(a.trySend(PeerId.random(), byteArrayOf(1))).isInstanceOf(PeerNotSubscribedException::class.java)
    }

    @Test
    fun `an inbound stream keeps its slot until its queued handshake has been handled`() {
        val eventThread = eventThread()
        val a = Node()
        val b = Node(WaggleConfig(maxInboundStreamsPerConnection = 2, handshakeTimeout = Duration.ofMinutes(1)), eventThread)
        a.connect(b)

        // b's event thread is held, as by a slow topic handler. Each stream sends its handshake and
        // goes away (b closes it on our write-close, which arrives after the handshake), so its
        // handshake task sits queued for an event thread that is not free.
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        try {
            (1..2).forEach { i ->
                val churned = a.subscribeAndHalfClose(b, "topic-$i".toByteArray())
                waitFor("b closed stream $i") { churned.closeFuture().isDone }
            }
            // Both slots are still taken by the queued handshakes: the next stream is refused.
            val refused = a.openSilentStream(b)
            waitFor("the next stream refused") { refused.closeFuture().isDone }
        } finally {
            release.countDown()
        }

        // Once the event thread has handled them, the slots are free again.
        waitFor("slots released") {
            val stream = a.openSilentStream(b)
            Thread.sleep(100)
            !stream.closeFuture().isDone.also { stream.close() }
        }
    }

    @Test
    fun `a topic too long for a peer to accept is refused on the calling thread`() {
        val a = Node(WaggleConfig(maxFrameSize = 100))
        val tooLong = ByteArray(WaggleConfig().maxTopicIdSize + 1)
        // Within maxTopicIdSize, but its TopicSubscription would not fit maxFrameSize.
        val tooLongForTheFrame = ByteArray(100)
        val peer = PeerId.random()

        listOf(tooLong, tooLongForTheFrame).forEach { t ->
            val calls = listOf(
                a.waggle.subscribe(t) { _, _, _, _, _ -> },
                a.waggle.unsubscribe(t),
                a.waggle.subscribers(t),
                a.waggle.send(t, peer, byteArrayOf(1), null, null)
            )
            calls.forEach { call ->
                assertThat(runCatching { call.getNow(null) }.exceptionOrNull()?.cause).isInstanceOf(IllegalArgumentException::class.java)
            }
        }
    }

    @Test
    fun `calls the event thread has not taken up yet count against the pending bound, topic bytes included`() {
        val eventThread = eventThread()
        val a = Node(WaggleConfig(maxFrameSize = 100, maxPendingSends = 2, maxPendingSendBytes = 100), eventThread)
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        try {
            // A 60-byte topic: two sends of a few bytes each no longer fit 100 bytes.
            val topic60 = ByteArray(60)
            val first = a.waggle.send(topic60, PeerId.random(), byteArrayOf(1), null, null)
            val second = a.waggle.send(topic60, PeerId.random(), byteArrayOf(1), null, null)
            assertThat(runCatching { second.getNow(null) }.exceptionOrNull()?.cause).isInstanceOf(QueueFullException::class.java)
            assertThat(first.isDone).isFalse()

            // Control calls take a pending slot too: with the send above, the second is one too many.
            val subscribed = a.waggle.subscribe("t1".toByteArray()) { _, _, _, _, _ -> }
            val refused = a.waggle.subscribers("t2".toByteArray())
            assertThat(runCatching { refused.getNow(null) }.exceptionOrNull()?.cause).isInstanceOf(QueueFullException::class.java)
            assertThat(subscribed.isDone).isFalse()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `closing fails pending calls once its cleanup has run and never blocks a waiting continuation`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val waitedForClose = CompletableFuture<Boolean>()
        val (pending, closed) = try {
            val pending = a.waggle.subscribers(topic)
            // A continuation that waits for the close: it must find it complete.
            pending.whenComplete { _, _ ->
                waitedForClose.complete(runCatching { a.waggle.closeAsync().get(2, TimeUnit.SECONDS) }.isSuccess)
            }
            val closed = a.waggle.closeAsync()
            // Both wait for the event thread.
            assertThat(closed.isDone).isFalse()
            assertThat(pending.isDone).isFalse()
            pending to closed
        } finally {
            release.countDown()
        }
        closed.get(5, TimeUnit.SECONDS)
        assertThat(runCatching { pending.get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause).isInstanceOf(IllegalStateException::class.java)
        assertThat(waitedForClose.get(5, TimeUnit.SECONDS)).isTrue()
        // Idempotent: a later call gets its own future, already complete.
        assertThat(a.waggle.closeAsync().isDone).isTrue()
        waitFor("b sees a unsubscribe") { b.unsubscribedPeers.size == 1 }
    }

    @Test
    fun `closing with an executor that refuses the cleanup runs it on the calling thread`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)
        eventThread.shutdown()
        eventThread.awaitTermination(5, TimeUnit.SECONDS)

        val closed = a.waggle.closeAsync()

        assertThat(closed.isDone).isTrue()
        waitFor("b sees a unsubscribe") { b.unsubscribedPeers.size == 1 }
        waitFor("b's subscription stream closed") { b.streamFailures.isNotEmpty() }
    }

    @Test
    fun `the first message of a peer that answers our subscription at once is delivered`() {
        // b sends the moment it sees our subscription.
        lateinit var b: Node
        val answer = object : WaggleEventListener {
            override fun onSubscribed(peer: PeerId, connection: Connection, topic: ByteArray) {
                b.waggle.send(topic, peer, byteArrayOf(1), null, byteArrayOf(1))
            }
        }
        val a = Node()
        b = Node(firstListener = answer)
        a.connect(b)

        // a's event thread pauses right after it asks for the stream, until it has queued b's
        // answer or a while has passed: whatever a does with the stream, it does after that.
        val answered = CountDownLatch(1)
        a.waggle.testHooks.frameQueued = { answered.countDown() }
        a.waggle.testHooks.afterStreamRequested = { answered.await(2, TimeUnit.SECONDS) }
        a.subscribe()

        waitFor("a got b's answer") { a.messages.size == 1 }
    }

    @Test
    fun `a cancelled call keeps its pending slot until its task has run`() {
        val eventThread = eventThread()
        val a = Node(WaggleConfig(maxPendingSends = 1), eventThread)
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        try {
            val first = a.waggle.subscribers(topic)
            first.cancel(true)
            // The cancel ends the future, not the queued task, which still holds the slot.
            val second = a.waggle.subscribers("other".toByteArray())
            assertThat(runCatching { second.getNow(null) }.exceptionOrNull()?.cause).isInstanceOf(QueueFullException::class.java)
        } finally {
            release.countDown()
        }
        // Once the task has run (behind it on the executor), the slot is free.
        eventThread.submit {}.get(5, TimeUnit.SECONDS)
        a.waggle.subscribers(topic).get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `a call already running when closing starts completes as it would have`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        waitFor("b sees the connection") { b.host.host.network.connections.size == 1 }
        // a's connection state exists by the time this ran.
        a.waggle.subscribers(topic).get(5, TimeUnit.SECONDS)

        // The subscribe is running on a's event thread, past its point of no return, when the
        // close comes.
        val running = CountDownLatch(1)
        val closing = CountDownLatch(1)
        a.waggle.testHooks.afterStreamRequested = {
            running.countDown()
            closing.await(5, TimeUnit.SECONDS)
        }
        val subscribed = a.waggle.subscribe(topic) { _, _, _, _, _ -> }
        check(running.await(5, TimeUnit.SECONDS)) { "subscribe did not run" }
        val closed = a.waggle.closeAsync()
        closing.countDown()

        subscribed.get(5, TimeUnit.SECONDS)
        closed.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `closing closes an inbound stream whose handshake is still waiting for the event thread`() {
        val eventThread = eventThread()
        val a = Node()
        val b = Node(executor = eventThread)
        val timers = CopyOnWriteArrayList<java.util.concurrent.Future<*>>()
        b.waggle.testHooks.handshakeTimeoutScheduled = { timers += it }
        a.connect(b)
        val stream = a.openSilentStream(b)
        waitFor("b has the stream") { timers.size == 1 }

        // b's queue: a hold, the close cleanup, a second hold, then the stream's admission task.
        val hold = CountDownLatch(1)
        eventThread.execute { hold.await() }
        val closed = b.waggle.closeAsync()
        eventThread.execute { CountDownLatch(1).await() }
        a.writeRawHandshake(stream, topic)
        waitFor("b read the handshake") { timers[0].isCancelled }
        hold.countDown()
        closed.get(5, TimeUnit.SECONDS)
        // The application shuts its executor down, dropping the admission task.
        eventThread.shutdownNow()

        waitFor("the stream closed") { stream.closeFuture().isDone }
    }

    @Test
    fun `cancelling one closeAsync future leaves the others alone`() {
        val a = Node()
        val first = a.waggle.closeAsync()
        first.cancel(true)

        a.waggle.closeAsync().get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `a call made from a continuation of the previous one finds its slot free`() {
        val a = Node(WaggleConfig(maxPendingSends = 1))

        // Runs inline as the first call completes, on the event thread.
        a.waggle.subscribers(topic).thenCompose { a.waggle.subscribers(topic) }.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `a send queued while its host stops still settles`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        // The send runs only once a's host has stopped and its Netty event loops are gone.
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val written = try {
            val written = a.waggle.send(topic, b.peerId, byteArrayOf(1), null, byteArrayOf(1))
            a.host.host.stop().get(10, TimeUnit.SECONDS)
            written
        } finally {
            release.countDown()
        }

        assertThat(runCatching { written.get(5, TimeUnit.SECONDS) }.exceptionOrNull()).isInstanceOf(ExecutionException::class.java)
    }

    @Test
    fun `handshakes waiting for the event thread are bounded across connections`() {
        val eventThread = eventThread()
        val a = Node()
        val b = Node(WaggleConfig(maxPendingHandshakes = 2), eventThread)
        val timers = CopyOnWriteArrayList<java.util.concurrent.Future<*>>()
        b.waggle.testHooks.handshakeTimeoutScheduled = { timers += it }
        a.connect(b)

        // b's event thread is held, as by a slow topic handler: each handshake read waits for it.
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        try {
            val waiting = (1..2).map { i ->
                a.openSilentStream(b).also { stream ->
                    a.writeRawHandshake(stream, "topic-$i".toByteArray())
                    waitFor("b read handshake $i") { timers.size == i && timers[i - 1].isCancelled }
                }
            }
            // One more is one too many, even on another connection: b closes it at once, while held.
            val third = a.openSilentStream(b, a.dialAdditionalConnection(b))
            a.writeRawHandshake(third, "topic-3".toByteArray())
            waitFor("the third stream closed") { third.closeFuture().isDone }
            assertThat(waiting.none { it.closeFuture().isDone }).isTrue()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a stream the muxer refuses outright fails for its connection only`() {
        val a = Node(WaggleConfig(reopenInitialBackoff = Duration.ofHours(1), reopenMaxBackoff = Duration.ofHours(1)))
        val b = Node()
        a.connect(b)
        waitFor("b sees the connection") { b.host.host.network.connections.size == 1 }

        // A connection whose muxer throws when asked for a stream, as a shut-down one may.
        val refusing = mockk<StreamMuxer.Session> {
            every { createStream(any<ProtocolBinding<Any>>()) } throws RejectedExecutionException("muxer gone")
            every { createStream(any<List<ProtocolBinding<Any>>>()) } throws RejectedExecutionException("muxer gone")
        }
        val secured = mockk<SecureChannel.Session> { every { remoteId } returns PeerId.random() }
        val broken = mockk<Connection> {
            every { closeFuture() } returns CompletableFuture()
            every { secureSession() } returns secured
            every { muxerSession() } returns refusing
        }
        a.waggle.handleConnection(broken)

        // Succeeds, as for a failure reported later: the other peer gets its subscription, and the
        // broken connection's failure is reported for it alone, to be retried.
        a.subscribe()
        waitFor("b sees a's subscription") { b.subscribedPeers.size == 1 }
        waitFor("the failure is reported") { a.failureEvents.isNotEmpty() }
        assertThat(a.failureEvents.single().cause).isInstanceOf(RejectedExecutionException::class.java)
        assertThat(a.failureEvents.single().willRetry).isTrue()
    }

    @Test
    fun `a send goes to the peer it was given, even if the caller reuses the PeerId's bytes`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val sent = try {
            // A PeerId over a buffer the caller then reuses, before the send has run.
            val buffer = b.peerId.bytes.copyOf()
            val sent = a.waggle.send(topic, PeerId(buffer), byteArrayOf(1), null, byteArrayOf(1))
            PeerId.random().bytes.copyInto(buffer)
            sent
        } finally {
            release.countDown()
        }

        sent.get(5, TimeUnit.SECONDS)
        waitFor("b got the frame") { b.messages.size == 1 }
    }

    @Test
    fun `a PeerId Waggle hands out can be changed without affecting Waggle`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        subscribeBoth(a, b)

        a.waggle.subscribers(topic).get(5, TimeUnit.SECONDS).single().bytes.fill(0)

        a.send(b, 1, null, byteArrayOf(1))
        waitFor("b got the frame") { b.messages.size == 1 }
    }

    @Test
    fun `closing from a topic handler completes`() {
        val a = Node()
        val b = Node()
        a.connect(b)
        val closed = CompletableFuture<CompletableFuture<Unit>>()
        // close() from the event thread itself, as a topic handler would.
        a.waggle.subscribe(topic) { _, _, _, _, _ -> closed.complete(a.waggle.closeAsync()) }.get(5, TimeUnit.SECONDS)
        waitFor("b sees a's subscription") { b.subscribedPeers.size == 1 }

        b.send(a, 1, null, byteArrayOf(1))

        closed.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS)
        waitFor("b sees a unsubscribe") { b.unsubscribedPeers.size == 1 }
    }

    @Test
    fun `adding a listener once closed fails`() {
        val a = Node()
        a.waggle.closeAsync().get(5, TimeUnit.SECONDS)

        assertThat(runCatching { a.waggle.addListener(object : WaggleEventListener {}) }.exceptionOrNull())
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `messages to a peer subscribed on two connections keep their order`() {
        val a = Node()
        val c = Node()
        // c's two connections to a, and a's side of each: the first is a's primary for c.
        val first = c.connect(a)
        waitFor("a sees the first connection") { a.host.host.network.connections.size == 1 }
        val firstOnA = a.host.host.network.connections.single()
        val second = c.dialAdditionalConnection(a)
        val secondOnA = a.host.host.network.connections.single { it !== firstOnA }
        check((secondOnA as P2PChannelOverNetty).nettyChannel.eventLoop() !== (firstOnA as P2PChannelOverNetty).nettyChannel.eventLoop()) {
            "both connections on one Netty event loop"
        }

        // c subscribes to a on both connections, as the Rust implementation does, and records what
        // arrives on either, in arrival order.
        val arrived = CopyOnWriteArrayList<Int>()
        fun subscribeOn(connection: Connection) {
            val stream = c.openSilentStream(a, connection)
            stream.pushHandler(LimitedProtobufVarint32FrameDecoder(65536))
            stream.pushHandler(ProtobufDecoder(ObjectPieces.getDefaultInstance()))
            stream.pushHandler(object : ChannelInboundHandlerAdapter() {
                override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                    arrived += (msg as ObjectPieces).objectID.byteAt(0).toInt()
                }
            })
            c.writeRawHandshake(stream, topic)
        }

        // First on the second connection only. The first message's write waits there, behind its
        // Netty thread, while c subscribes on a's primary connection too and a sends the second.
        subscribeOn(second)
        waitFor("a sees the first subscription") { a.subscribedPeers.size == 1 }
        withNettyLoopHeld(secondOnA) {
            a.waggle.send(topic, c.peerId, byteArrayOf(1), null, byteArrayOf(1))
            subscribeOn(first)
            waitFor("a sees the second subscription") { a.subscribedPeers.size == 2 }
            a.waggle.send(topic, c.peerId, byteArrayOf(2), null, byteArrayOf(2))
            Thread.sleep(300)
        }

        waitFor("both arrived") { arrived.size == 2 }
        assertThat(arrived).containsExactly(1, 2)
    }

    @Test
    fun `the stream chosen for a topic is forgotten once it closes`() {
        val a = Node()
        val b = Node()
        a.connect(b)

        // b follows one topic after another; a sends on each, which chooses its stream.
        (1..3).forEach { i ->
            val t = "topic-$i".toByteArray()
            b.subscribe(t)
            waitFor("a sees subscription $i") { a.subscribedPeers.size == i }
            a.send(b, i, null, byteArrayOf(1), t)
            b.waggle.unsubscribe(t).get(5, TimeUnit.SECONDS)
            waitFor("a sees unsubscription $i") { a.unsubscribedPeers.size == i }
        }

        assertThat(a.waggle.chosenSendStreams().get(5, TimeUnit.SECONDS)).isZero()
    }

    @Test
    fun `a send skips a stream that closed before the event thread heard of it`() {
        val eventThread = eventThread()
        val a = Node(executor = eventThread)
        val c = Node()
        val first = c.connect(a)
        waitFor("a sees the first connection") { a.host.host.network.connections.size == 1 }
        val second = c.dialAdditionalConnection(a)

        // c subscribes to a on both connections, as the Rust implementation does.
        val arrived = CopyOnWriteArrayList<Int>()
        fun subscribeOn(connection: Connection): Stream {
            val stream = c.openSilentStream(a, connection)
            stream.pushHandler(LimitedProtobufVarint32FrameDecoder(65536))
            stream.pushHandler(ProtobufDecoder(ObjectPieces.getDefaultInstance()))
            stream.pushHandler(object : ChannelInboundHandlerAdapter() {
                override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                    arrived += (msg as ObjectPieces).objectID.byteAt(0).toInt()
                }
            })
            c.writeRawHandshake(stream, topic)
            return stream
        }
        val onFirst = subscribeOn(first)
        subscribeOn(second)
        waitFor("a sees both subscriptions") { a.subscribedPeers.size == 2 }
        // Chooses the stream on a's primary connection, the first. Written is not received: wait
        // until c has it, so that closing that stream below cannot lose it.
        a.waggle.send(topic, c.peerId, byteArrayOf(0), null, byteArrayOf(0)).get(5, TimeUnit.SECONDS)
        waitFor("c got frame 0") { arrived.contains(0) }

        // That stream closes for good while a send waits for a's event thread, which only learns
        // of the close after running the send.
        val release = CountDownLatch(1)
        eventThread.execute { release.await() }
        val sent = try {
            val sent = a.waggle.send(topic, c.peerId, byteArrayOf(1), null, byteArrayOf(1))
            onFirst.close()
            waitFor("a's side closed") {
                a.host.host.streams.count { !it.isInitiator && it.getProtocol().getNow(null) == WAGGLE_PROTOCOL_ID } == 1
            }
            sent
        } finally {
            release.countDown()
        }

        // It goes over the subscription still open.
        sent.get(5, TimeUnit.SECONDS)
        waitFor("both arrived") { arrived.size == 2 }
        assertThat(arrived).containsExactly(0, 1)
    }
}
