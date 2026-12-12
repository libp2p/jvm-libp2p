package io.libp2p.tools.xray

import com.google.protobuf.ByteString
import io.libp2p.core.Connection
import io.libp2p.core.Host
import io.libp2p.core.P2PChannel
import io.libp2p.core.P2PChannelHandler
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.dsl.Builder
import io.libp2p.core.dsl.host
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.mux.StreamMuxerProtocol
import io.libp2p.core.pubsub.Subscriber
import io.libp2p.core.pubsub.Topic
import io.libp2p.etc.events.ProtocolNegotiationSucceeded
import io.libp2p.etc.types.toByteArray
import io.libp2p.etc.types.toByteBuf
import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.libp2p.pubsub.gossip.Gossip
import io.libp2p.tools.xray.pb.XrayProto.ClientHello
import io.libp2p.tools.xray.pb.XrayProto.Direction
import io.libp2p.tools.xray.pb.XrayProto.Envelope
import io.libp2p.tools.xray.pb.XrayProto.ServerHello
import io.libp2p.transport.quic.QuicTransport
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import pubsub.pb.Rpc
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class XrayProbeTest {

    /**
     * Ingest backend that applies envelopes the way the xray processor does (`internal/ingest`,
     * `internal/processor`): it keeps the per-source state across reconnects of the same boot ID,
     * reports `last_acked_seq` in the ServerHello, resets on SnapshotStart and dedupes live envelopes by seq.
     *
     * @param stalledSessions the first sessions stay connected but stop reading after the handshake
     * @param readBytesPerSecond throttles reads, to simulate a slow but healthy link (0 = unthrottled)
     */
    private class FakeIngest(private val stalledSessions: Int = 0, private val readBytesPerSecond: Int = 0) : AutoCloseable {
        val server = ServerSocket().apply {
            if (stalledSessions > 0 || readBytesPerSecond > 0) receiveBufferSize = 4096
            bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 10)
        }

        /** Everything received, one list per session. */
        val sessions = CopyOnWriteArrayList<CopyOnWriteArrayList<Envelope>>()
        val hellos = CopyOnWriteArrayList<ClientHello>()
        val serverHellos = CopyOnWriteArrayList<ServerHello>()

        /** The envelopes the backend applied, in order. */
        val applied = CopyOnWriteArrayList<Envelope>()

        /** Envelopes of the session with this index are received but neither applied nor acked. */
        @Volatile
        var withheldSession = -1

        /** When true, connections are closed before the handshake, as if the backend were down. */
        @Volatile
        var refusing = false

        private val lock = Any()
        private var bootId: ByteString? = null
        private var lastApplied = 0L
        private val handlers = CopyOnWriteArrayList<Thread>()
        private val sockets = CopyOnWriteArrayList<Socket>()

        @Volatile
        var current: Socket? = null

        private val acceptor = Thread {
            while (!server.isClosed) {
                val s = try {
                    server.accept()
                } catch (ignored: IOException) {
                    return@Thread
                }
                if (refusing) {
                    s.close()
                    continue
                }
                current = s
                sockets += s
                val stall = synchronized(lock) { hellos.size < stalledSessions }
                handlers += Thread { serve(s, stall) }.apply { isDaemon = true }.also { it.start() }
            }
        }.apply { isDaemon = true }

        init {
            acceptor.start()
        }

        private fun serve(s: Socket, stall: Boolean) {
            try {
                val input = BufferedInputStream(throttled(s.getInputStream()))
                val hello = XrayWire.read(input, XrayWire.CLIENT_HELLO, ClientHello.parser())
                val envs = CopyOnWriteArrayList<Envelope>()
                val index: Int
                val serverHello = synchronized(lock) {
                    hellos += hello
                    index = sessions.size
                    sessions += envs
                    if (hello.bootId != bootId) {
                        bootId = hello.bootId
                        lastApplied = 0
                    }
                    ServerHello.newBuilder()
                        .setProtocolVersion(XrayWire.INGEST_PROTOCOL_VERSION)
                        .setSourceId("src")
                        .setLastAckedSeq(lastApplied)
                        .build()
                }
                serverHellos += serverHello
                XrayWire.write(s.getOutputStream(), XrayWire.SERVER_HELLO, serverHello)
                if (stall) {
                    // a backend that stays connected but stops reading
                    Thread.sleep(Long.MAX_VALUE)
                }
                while (true) {
                    val env = XrayWire.read(input, XrayWire.ENVELOPE, Envelope.parser())
                    envs += env
                    if (index == withheldSession) continue
                    synchronized(lock) {
                        if (env.hasSnapshotStart()) {
                            lastApplied = 0
                        } else if (env.seq != 0L && env.seq <= lastApplied) {
                            return@synchronized
                        }
                        applied += env
                        if (env.seq > lastApplied) lastApplied = env.seq
                    }
                }
            } catch (ignored: IOException) {
            } catch (ignored: InterruptedException) {
            } finally {
                s.close()
            }
        }

        private fun throttled(input: InputStream): InputStream =
            if (readBytesPerSecond == 0) {
                input
            } else {
                object : FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, minOf(len, 16 * 1024))
                        if (n > 0) Thread.sleep(n * 1000L / readBytesPerSecond)
                        return n
                    }
                }
            }

        /** Simulates a backend restart: the next attach starts from scratch. */
        fun forgetState() = synchronized(lock) {
            bootId = null
            lastApplied = 0
        }

        val address get() = "127.0.0.1:${server.localPort}"

        fun decoded() = Decoded(applied.toList())

        override fun close() {
            server.close()
            // after this no socket or handler can be added
            acceptor.join(5000)
            sockets.forEach { it.close() }
            handlers.forEach { it.interrupt() }
            handlers.forEach { it.join(5000) }
        }
    }

    /** Decodes applied envelopes the way the xray processor does: a SnapshotStart resets all per-source state. */
    private class Decoded(envs: List<Envelope>) {
        val protocols = mutableMapOf<Long, String>()
        val data = mutableMapOf<Pair<Long, Direction>, ByteArrayOutputStream>()
        val closed = mutableSetOf<Long>()

        // processor/peers.go: peer alias -> live conn aliases; a peer goes away with its last connection
        val peers = mutableMapOf<Long, MutableSet<Long>>()
        val peerIds = mutableMapOf<Long, ByteString>()
        val ignoredConns = mutableListOf<Long>()

        init {
            assertThat(envs.first().hasSnapshotStart()).isTrue()
            val strings = mutableMapOf<Int, String>()
            var lastSeq = 0L
            for (env in envs) {
                if (env.seq != 0L) {
                    assertThat(env.seq).isGreaterThan(lastSeq)
                    lastSeq = env.seq
                }
                when {
                    env.hasSnapshotStart() -> {
                        strings.clear()
                        protocols.clear()
                        data.clear()
                        peers.clear()
                        lastSeq = 0
                    }
                    env.hasStringDef() -> strings[env.stringDef.id] = env.stringDef.value
                    env.hasPeerUpsert() -> {
                        peers.getOrPut(env.peerUpsert.peerAlias) { mutableSetOf() }
                        peerIds[env.peerUpsert.peerAlias] = env.peerUpsert.peerId
                    }
                    env.hasConnectionUpsert() -> {
                        val conns = peers[env.connectionUpsert.peerAlias]
                        if (conns == null) ignoredConns += env.connectionUpsert.connAlias else conns += env.connectionUpsert.connAlias
                    }
                    env.hasConnectionClosed() -> {
                        val alias = env.connectionClosed.connAlias
                        peers.values.forEach { it -= alias }
                        peers.values.removeIf { it.isEmpty() }
                    }
                    env.hasStreamUpsert() -> protocols[env.streamUpsert.streamAlias] = strings[env.streamUpsert.protocolId] ?: ""
                    env.hasStreamClosed() -> closed += env.streamClosed.streamAlias
                    env.hasStreamChunk() -> {
                        val alias = env.streamChunk.streamAlias
                        if (alias in protocols) {
                            assertThat(alias).describedAs("no chunks after StreamClosed").isNotIn(closed)
                            data.getOrPut(alias to env.streamChunk.direction) { ByteArrayOutputStream() }
                                .write(env.streamChunk.data.toByteArray())
                        }
                    }
                }
            }
        }

        fun bytes(protocol: String, dir: Direction): List<ByteArray> =
            data.filterKeys { (alias, d) -> d == dir && protocols[alias] == protocol }.values.map { it.toByteArray() }

        fun streams(protocol: String) = protocols.filterValues { it == protocol }.keys

        /** Parses all meshsub bytes of [dir] as varint-delimited RPCs; fails on any leftover bytes. */
        fun meshsubRpcs(dir: Direction): List<Rpc.RPC> =
            data.filterKeys { (alias, d) -> d == dir && protocols.getValue(alias).startsWith("/meshsub/") }
                .values.flatMap { bytes ->
                    val input = ByteArrayInputStream(bytes.toByteArray())
                    generateSequence { Rpc.RPC.parseDelimitedFrom(input) }.toList()
                        .also { assertThat(input.available()).isZero() }
                }

        fun published(dir: Direction): List<String> =
            meshsubRpcs(dir).flatMap { it.publishList }.map { String(it.data.toByteArray()) }
    }

    /**
     * Request/response the way Teku does it: the requester half-closes after sending its request,
     * the responder answers once it has read the whole request, then half-closes too.
     * The controller completes with the bytes received from the other side.
     */
    private class ReqResp(
        var request: ByteArray = ByteArray(0),
        private val response: ByteArray = ByteArray(0)
    ) : P2PChannelHandler<CompletableFuture<ByteArray>> {
        override fun initChannel(ch: P2PChannel): CompletableFuture<CompletableFuture<ByteArray>> {
            val stream = ch as Stream
            val received = CompletableFuture<ByteArray>()
            stream.pushHandler(object : ChannelInboundHandlerAdapter() {
                val acc = ByteArrayOutputStream()

                override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                    msg as ByteBuf
                    acc.write(msg.toByteArray())
                    msg.release()
                }

                override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                    if (evt == RemoteWriteClosed) {
                        received.complete(acc.toByteArray())
                        if (!stream.isInitiator) {
                            stream.writeAndFlush(response.toByteBuf())
                            stream.closeWrite()
                        }
                    }
                    ctx.fireUserEventTriggered(evt)
                }
            })
            if (stream.isInitiator) {
                stream.writeAndFlush(request.toByteBuf())
                stream.closeWrite()
            }
            return CompletableFuture.completedFuture(received)
        }
    }

    enum class Net { MPLEX, YAMUX, QUIC }

    /** A probed host (`probed`) and a plain one (`peer`) listening on [peerAddr]. */
    private inner class Hosts(net: Net, probe: XrayProbe, probedProtocols: List<ProtocolBinding<Any>> = emptyList(), peerProtocols: List<ProtocolBinding<Any>> = emptyList()) : AutoCloseable {
        val peerAddr = Multiaddr(
            Random().nextInt(20_000).let { if (net == Net.QUIC) "/ip4/127.0.0.1/udp/${it + 20_000}/quic-v1" else "/ip4/127.0.0.1/tcp/${it + 20_000}" }
        )
        val probed: Host = host {
            net(net)
            protocols { probedProtocols.forEach { +it } }
            probe.install(this)
        }
        val peer: Host = host {
            net(net)
            network { listen(peerAddr.toString()) }
            protocols { peerProtocols.forEach { +it } }
        }

        init {
            probed.start().get(5, TimeUnit.SECONDS)
            peer.start().get(5, TimeUnit.SECONDS)
        }

        fun connect(): Connection = probed.network.connect(peer.peerId, peerAddr).get(10, TimeUnit.SECONDS)

        /** Opens a [protocol] stream from the probed host and returns its controller. */
        fun <T> newStream(protocol: String): T =
            probed.newStream<T>(listOf(protocol), peer.peerId, peerAddr).controller.get(10, TimeUnit.SECONDS)

        override fun close() {
            probed.stop().get(5, TimeUnit.SECONDS)
            peer.stop().get(5, TimeUnit.SECONDS)
        }
    }

    private fun Builder.net(net: Net) {
        when (net) {
            Net.QUIC -> secureTransports { add { k, p -> QuicTransport.ECDSA(k, p) } }
            Net.MPLEX -> muxers { +StreamMuxerProtocol.Mplex }
            Net.YAMUX -> muxers { +StreamMuxerProtocol.getYamux() }
        }
    }

    private val topic = Topic("/eth2/00000000/beacon_attestation_0/ssz_snappy")

    /** Polls [predicate]; a failure while polling (e.g. a read split mid-RPC) just means "not yet". */
    private fun waitFor(timeout: Duration = Duration.ofSeconds(10), predicate: () -> Boolean) {
        var lastError: Throwable? = null
        repeat((timeout.toMillis() / 100).toInt()) {
            try {
                if (predicate()) return
            } catch (e: Throwable) {
                lastError = e
            }
            Thread.sleep(100)
        }
        throw TimeoutException("Timeout waiting for condition").also { e -> lastError?.let { e.initCause(it) } }
    }

    private fun reqResp(name: String, request: ByteArray = ByteArray(0), response: ByteArray = ByteArray(0)) =
        reqResp(name, ReqResp(request, response))

    private fun reqResp(name: String, handler: ReqResp) =
        @Suppress("UNCHECKED_CAST")
        (ProtocolBinding.createSimple(name, handler) as ProtocolBinding<Any>)

    @ParameterizedTest
    @EnumSource(Net::class, names = ["MPLEX", "QUIC"])
    fun `probe captures aligned meshsub bytes`(net: Net) {
        val gossip1 = Gossip()
        val gossip2 = Gossip()
        val received1 = CopyOnWriteArrayList<String>()
        val received2 = CopyOnWriteArrayList<String>()

        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                Hosts(net, probe, listOf(gossip1), listOf(gossip2)).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()

                    gossip1.subscribe(Subscriber { received1 += String(it.data.toByteArray()) }, topic)
                    gossip2.subscribe(Subscriber { received2 += String(it.data.toByteArray()) }, topic)
                    hosts.connect()
                    waitFor { gossip1.getPeerTopics().join().values.flatten().contains(topic) }
                    waitFor { gossip2.getPeerTopics().join().values.flatten().contains(topic) }

                    fun exchange(tag: String) {
                        gossip1.createPublisher(null).publish("out-$tag".toByteArray().toByteBuf(), topic).get(5, TimeUnit.SECONDS)
                        gossip2.createPublisher(null).publish("in-$tag".toByteArray().toByteBuf(), topic).get(5, TimeUnit.SECONDS)
                        waitFor { "out-$tag" in received2 && "in-$tag" in received1 }
                        waitFor {
                            val decoded = ingest.decoded()
                            "out-$tag" in decoded.published(Direction.DIRECTION_OUT) &&
                                "in-$tag" in decoded.published(Direction.DIRECTION_IN)
                        }
                    }

                    exchange("1")
                    assertThat(ingest.hellos.first().peerId.toByteArray()).isEqualTo(hosts.probed.peerId.bytes)
                    assertThat(ingest.hellos.first().clientName).isEqualTo("jvm-libp2p-test")
                    assertThat(ingest.hellos.first().startedAtNs).isEqualTo(ManagementFactory.getRuntimeMXBean().startTime * 1_000_000L)

                    // drop the ingest connection: the backend still has our state, so the probe replays what it missed
                    ingest.current!!.close()
                    waitFor { ingest.sessions.size == 2 }
                    exchange("2")
                    assertThat(ingest.serverHellos[1].lastAckedSeq).isPositive()
                    assertThat(ingest.sessions[1]).noneMatch { it.hasSnapshotStart() }

                    // a backend that lost our state gets a snapshot with the open meshsub streams
                    ingest.forgetState()
                    ingest.current!!.close()
                    waitFor { ingest.sessions.size == 3 && ingest.sessions[2].any { it.hasSnapshotEnd() } }
                    val snapshot = ingest.sessions[2].takeWhile { !it.hasSnapshotEnd() }
                    assertThat(snapshot).allMatch { it.seq == 0L }
                    assertThat(Decoded(snapshot).protocols.values).anyMatch { it.startsWith("/meshsub/") }
                    exchange("3")

                    assertThat(ingest.applied).noneMatch {
                        it.hasStreamChunk() && String(it.streamChunk.data.toByteArray()).contains("/multistream/")
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Net::class)
    fun `response after the requester half-closes is captured`(net: Net) {
        val protocol = "/test/reqresp/1"
        val request = "request".toByteArray()
        val response = ByteArray(10_000) { it.toByte() }
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                Hosts(net, probe, listOf(reqResp(protocol, request = request)), listOf(reqResp(protocol, response = response))).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                    hosts.connect()

                    assertThat(hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)).isEqualTo(response)

                    waitFor { ingest.decoded().streams(protocol).let { it.isNotEmpty() && ingest.decoded().closed.containsAll(it) } }
                    val decoded = ingest.decoded()
                    assertThat(decoded.bytes(protocol, Direction.DIRECTION_OUT)).containsExactly(request)
                    assertThat(decoded.bytes(protocol, Direction.DIRECTION_IN)).containsExactly(response)
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Net::class)
    fun `writes larger than the ingest message cap are split`(net: Net) {
        val protocol = "/test/reqresp/1"
        val request = ByteArray(10 shl 20) { (it * 31).toByte() }
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                Hosts(net, probe, listOf(reqResp(protocol, request = request)), listOf(reqResp(protocol))).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                    hosts.connect()

                    hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)

                    waitFor { ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).singleOrNull()?.size == request.size }
                    assertThat(ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).single()).isEqualTo(request)
                    assertThat(ingest.sessions).hasSize(1)
                    assertThat(ingest.applied).allMatch { it.serializedSize <= XrayWire.MAX_MESSAGE_SIZE }
                }
            }
        }
    }

    @Test
    fun `a peer that reconnects is announced again`() {
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                Hosts(Net.MPLEX, probe).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()

                    repeat(2) {
                        val conn = hosts.connect()
                        waitFor { ingest.decoded().peers.isNotEmpty() }
                        conn.close().get(5, TimeUnit.SECONDS)
                        waitFor { ingest.applied.count { it.hasConnectionClosed() } == it + 1 }
                        assertThat(ingest.decoded().peers).isEmpty()
                    }
                    hosts.connect()
                    waitFor { ingest.applied.count { it.hasConnectionUpsert() } == 3 }
                    val decoded = ingest.decoded()
                    assertThat(decoded.ignoredConns).isEmpty()
                    assertThat(decoded.peers.keys.map { decoded.peerIds.getValue(it).toByteArray() })
                        .containsExactly(hosts.peer.peerId.bytes)
                }
            }
        }
    }

    @Test
    fun `stream negotiated before the connection is set up still works and is tracked`() {
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                val builder = Builder()
                probe.install(builder)
                probe.start(PeerId.random())
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()

                // an outbound QUIC connection accepts inbound streams before its secure session is set
                var secureSessionSet = false
                val conn = mockk<Connection>(relaxed = true)
                every { conn.secureSession() } answers {
                    if (secureSessionSet) mockk(relaxed = true) { every { remoteId } returns PeerId.random() } else throw UninitializedPropertyAccessException("secureSession")
                }
                every { conn.closeFuture() } returns CompletableFuture()
                val channel = EmbeddedChannel()
                val stream = mockStream(conn, channel)
                builder.debug { streamHandler.handlers.forEach { it.visit(stream) } }
                val events = CopyOnWriteArrayList<Any>()
                val reads = CopyOnWriteArrayList<Any>()
                channel.pipeline().addLast(object : ChannelInboundHandlerAdapter() {
                    override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                        events += evt
                    }

                    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                        reads += msg
                    }
                })

                val negotiated = ProtocolNegotiationSucceeded("/test/early/1")
                channel.pipeline().fireUserEventTriggered(negotiated)
                assertThat(events).containsExactly(negotiated)
                channel.writeInbound("early".toByteArray().toByteBuf())
                assertThat(reads).hasSize(1)

                secureSessionSet = true
                builder.connectionHandlers { forEach { it.handleConnection(conn) } }
                channel.writeInbound("late".toByteArray().toByteBuf())

                waitFor { ingest.decoded().bytes("/test/early/1", Direction.DIRECTION_IN).singleOrNull()?.contentEquals("earlylate".toByteArray()) == true }
                assertThat(ingest.decoded().peers).hasSize(1)
            }
        }
    }

    @Test
    fun `a failing probe never breaks the stream or the connection handlers`() {
        XrayProbe("127.0.0.1:1", "jvm-libp2p-test").use { probe ->
            val builder = Builder()
            probe.install(builder)
            val conn = mockk<Connection> {
                every { secureSession() } throws IllegalStateException("boom")
                every { closeFuture() } throws IllegalStateException("boom")
            }
            builder.connectionHandlers { forEach { it.handleConnection(conn) } }

            val channel = EmbeddedChannel()
            val stream = mockStream(conn, channel)
            every { stream.closeFuture() } throws IllegalStateException("boom")
            builder.debug { streamHandler.handlers.forEach { it.visit(stream) } }
            val events = CopyOnWriteArrayList<Any>()
            channel.pipeline().addLast(object : ChannelInboundHandlerAdapter() {
                override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                    events += evt
                }
            })
            val negotiated = ProtocolNegotiationSucceeded("/test/1")
            channel.pipeline().fireUserEventTriggered(negotiated)
            assertThat(events).containsExactly(negotiated)
            channel.writeInbound("in".toByteArray().toByteBuf())
            assertThat(channel.readInbound<ByteBuf>().toByteArray()).isEqualTo("in".toByteArray())
            channel.writeOutbound("out".toByteArray().toByteBuf())
            assertThat(channel.readOutbound<ByteBuf>().toByteArray()).isEqualTo("out".toByteArray())
            channel.checkException()
        }
    }

    private fun mockStream(conn: Connection, channel: EmbeddedChannel): Stream {
        val handler = slot<ChannelHandler>()
        return mockk(relaxed = true) {
            every { connection } returns conn
            every { isInitiator } returns false
            every { closeFuture() } returns CompletableFuture()
            every { pushHandler(capture(handler)) } answers { channel.pipeline().addLast(handler.captured) }
        }
    }

    @Test
    fun `reconnect in the middle of an RPC keeps the stream aligned`() {
        val protocol = "/test/raw/1"

        @Suppress("UNCHECKED_CAST")
        val rawAny = ProtocolBinding.createSimple(protocol) { ch -> CompletableFuture.completedFuture(ch as Stream) } as ProtocolBinding<Any>
        val rpc = Rpc.RPC.newBuilder()
            .addPublish(Rpc.Message.newBuilder().setData(ByteString.copyFrom(ByteArray(1000) { it.toByte() })))
            .build()
        val frame = ByteArrayOutputStream().also { rpc.writeDelimitedTo(it) }.toByteArray()
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                Hosts(Net.MPLEX, probe, listOf(rawAny), listOf(rawAny)).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                    hosts.connect()
                    val stream = hosts.newStream<Stream>(protocol)
                    fun applied() = ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).singleOrNull()?.size ?: 0

                    stream.writeAndFlush(frame.copyOfRange(0, 500).toByteBuf())
                    waitFor { applied() == 500 }

                    // the backend receives the rest of the RPC but goes away before applying it
                    ingest.withheldSession = 0
                    stream.writeAndFlush(frame.copyOfRange(500, frame.size).toByteBuf())
                    waitFor { ingest.sessions[0].any { it.hasStreamChunk() && it.streamChunk.data.size() == frame.size - 500 } }
                    val withheld = ingest.sessions[0].last { it.hasStreamChunk() }
                    assertThat(applied()).isEqualTo(500)
                    ingest.current!!.close()

                    // so the probe has to replay it
                    waitFor { applied() == frame.size }
                    assertThat(ingest.serverHellos[1].lastAckedSeq).isPositive().isLessThan(withheld.seq)
                    assertThat(ingest.sessions[1]).noneMatch { it.hasSnapshotStart() }
                    assertThat(ingest.sessions[1]).contains(withheld)
                    val bytes = ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).single()
                    assertThat(Rpc.RPC.parseDelimitedFrom(ByteArrayInputStream(bytes))).isEqualTo(rpc)
                }
            }
        }
    }

    @Test
    fun `a stale last acked seq after an overflow gets a snapshot`() {
        val protocol = "/test/reqresp/1"
        val requester = ReqResp("before".toByteArray())
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test", XrayProbe.MIN_BUFFERED_BYTES).use { probe ->
                Hosts(Net.MPLEX, probe, listOf(reqResp(protocol, requester)), listOf(reqResp(protocol))).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                    hosts.connect()
                    hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                    waitFor { ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).isNotEmpty() }

                    // the backend goes away, keeping our state, while we overflow
                    ingest.refusing = true
                    ingest.current!!.close()
                    requester.request = ByteArray(4 shl 20)
                    repeat(20) {
                        if (probe.dropped == 0L) hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                    }
                    assertThat(probe.dropped).isPositive()
                    ingest.refusing = false

                    waitFor { ingest.sessions.size == 2 && ingest.sessions[1].any { it.hasSnapshotEnd() } }
                    assertThat(ingest.serverHellos[1].lastAckedSeq).isPositive()
                    assertThat(ingest.sessions[1].first().hasSnapshotStart()).isTrue()
                    requester.request = "after".toByteArray()
                    hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                    waitFor { ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).any { it.contentEquals(requester.request) } }
                }
            }
        }
    }

    /** Opens mocked streams through the probe's stream tap. */
    private inner class Tapper(probe: XrayProbe) {
        private val builder = Builder().also { probe.install(it) }

        fun tap(conn: Connection, protocol: String): EmbeddedChannel {
            val channel = EmbeddedChannel()
            val stream = mockStream(conn, channel)
            builder.debug { streamHandler.handlers.forEach { it.visit(stream) } }
            channel.pipeline().fireUserEventTriggered(ProtocolNegotiationSucceeded(protocol))
            return channel
        }

        fun connected(conn: Connection) = builder.connectionHandlers { forEach { it.handleConnection(conn) } }
    }

    private fun mockConnection(closed: Boolean = false): Connection {
        val remote = PeerId.random()
        return mockk(relaxed = true) {
            every { secureSession() } returns mockk(relaxed = true) { every { remoteId } returns remote }
            every { closeFuture() } returns if (closed) CompletableFuture.completedFuture(Unit) else CompletableFuture()
        }
    }

    /** A probe without a sink: the first [XrayProbe.catchUp] stands in for the attach, [drain] for the sink. */
    private fun detachedProbe() = XrayProbe("127.0.0.1:1", "jvm-libp2p-test", XrayProbe.MIN_BUFFERED_BYTES).also { it.catchUp(0) }

    private fun XrayProbe.drain(): List<Envelope> =
        generateSequence { nextBatch(0, Long.MAX_VALUE)?.takeIf { it.isNotEmpty() } }.flatten().toList()

    private fun EmbeddedChannel.writeBytes(size: Int) {
        writeOutbound(ByteArray(size).toByteBuf())
        readOutbound<ByteBuf>().release()
    }

    @Test
    fun `a gossip-sized write fits in the smallest buffer`() {
        detachedProbe().use { probe ->
            val channel = Tapper(probe).tap(mockConnection(), "/meshsub/1.2.0")
            channel.writeBytes(10 shl 20)
            assertThat(probe.dropped).isZero()
            val chunks = probe.drain().filter { it.hasStreamChunk() }
            assertThat(chunks.sumOf { it.streamChunk.data.size() }).isEqualTo(10 shl 20)
            assertThat(chunks).allMatch { it.serializedSize <= XrayWire.MAX_MESSAGE_SIZE }
        }
    }

    @Test
    fun `a write that does not fit overflows as a whole`() {
        val write = 10 shl 20
        val chunksPerWrite = write / XrayProbe.MAX_CHUNK_DATA
        detachedProbe().use { probe ->
            val channel = Tapper(probe).tap(mockConnection(), "/meshsub/1.2.0")
            probe.drain()

            // sent envelopes make room for new ones
            channel.writeBytes(write)
            probe.drain()
            channel.writeBytes(write)
            assertThat(probe.dropped).isZero()

            // unsent ones don't: the second write is dropped as a whole, with everything unsent
            channel.writeBytes(write)
            assertThat(probe.dropped).isEqualTo(2L * chunksPerWrite)
            assertThat(probe.bufferedBytes).isZero()
            // and so is everything until the snapshot
            channel.writeBytes(1)
            assertThat(probe.dropped).isEqualTo(2L * chunksPerWrite + 1)

            val snapshot = probe.drain()
            assertThat(snapshot.first().hasSnapshotStart()).isTrue()
            assertThat(snapshot.last().hasSnapshotEnd()).isTrue()
            channel.writeBytes(write)
            assertThat(probe.dropped).isEqualTo(2L * chunksPerWrite + 1)
            assertThat(probe.drain().sumOf { it.streamChunk.data.size() }).isEqualTo(write)
        }
    }

    @Test
    fun `a stream negotiated on a closed connection is not tracked`() {
        detachedProbe().use { probe ->
            val tapper = Tapper(probe)
            val conn = mockConnection(closed = true)
            tapper.connected(conn)
            tapper.tap(conn, "/test/1").writeInbound("late".toByteArray().toByteBuf())
            assertThat(probe.drain()).isEmpty()
        }
    }

    @Test
    fun `a closed probe tells the sink to stop`() {
        val probe = detachedProbe()
        probe.close()
        assertThat(probe.catchUp(5)).isNull()
        assertThat(probe.nextBatch(0, Long.MAX_VALUE)).isNull()
    }

    @Test
    fun `invalid settings fail fast`() {
        assertThatThrownBy { XrayProbe("127.0.0.1:70000", "x") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { XrayProbe("127.0.0.1", "x") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { XrayProbe(":9000", "x") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { XrayProbe("127.0.0.1:9000", "x", writeTimeout = Duration.ofNanos(500_000)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { XrayProbe("127.0.0.1:9000", "x", writeTimeout = Duration.ofDays(1_000_000)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { XrayProbe("127.0.0.1:9000", "x", XrayProbe.MIN_BUFFERED_BYTES - 1) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a failing stream tap setup does not break the stream`() {
        XrayProbe("127.0.0.1:1", "jvm-libp2p-test").use { probe ->
            val builder = Builder()
            probe.install(builder)
            val stream = mockk<Stream>(relaxed = true) {
                every { pushHandler(any()) } throws IllegalStateException("boom")
            }
            builder.debug { streamHandler.handlers.forEach { it.visit(stream) } }
        }
    }

    @Test
    fun `the sink survives unexpected exceptions and errors`() {
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                val attempts = AtomicInteger()
                probe.resolveAddress = { host, port ->
                    when (attempts.incrementAndGet()) {
                        1 -> throw IllegalStateException("boom")
                        2 -> throw AssertionError("boom")
                    }
                    InetSocketAddress(host, port)
                }
                probe.start(PeerId.random())
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
            }
        }
    }

    @Test
    fun `an envelope too big to write is dropped and forces a snapshot`() {
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                probe.start(PeerId.random())
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                val tapper = Tapper(probe)
                val conn = mockConnection()
                // its StringDef is over the ingest cap (multistream caps protocol IDs at about 1 KiB, so only a bug could do this)
                tapper.tap(conn, "/" + "x".repeat(XrayWire.MAX_MESSAGE_SIZE))
                // the resync snapshot follows the initial one in the same session
                waitFor { ingest.sessions.single().count { it.hasSnapshotEnd() } == 2 }
                // the StringDef dropped by the sink, the StreamUpsert behind it, and the StringDef skipped in the snapshot
                assertThat(probe.dropped).isEqualTo(3)
                tapper.tap(conn, "/test/after/1").writeInbound("after".toByteArray().toByteBuf())

                waitFor { ingest.decoded().bytes("/test/after/1", Direction.DIRECTION_IN).singleOrNull()?.contentEquals("after".toByteArray()) == true }
                Thread.sleep(500)
                assertThat(ingest.sessions.size).isLessThanOrEqualTo(2)
                assertThat(ingest.sessions.flatten()).allMatch { it.serializedSize <= XrayWire.MAX_MESSAGE_SIZE }
            }
        }
    }

    @Test
    fun `a slow but healthy backend gets a large snapshot`() {
        FakeIngest(readBytesPerSecond = 1 shl 20).use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test", writeTimeout = Duration.ofSeconds(1)).use { probe ->
                val tapper = Tapper(probe)
                val conn = mockConnection()
                // about 8 MB of snapshot, well over what the link carries in writeTimeout
                repeat(4000) { tapper.tap(conn, "/test/$it/" + "x".repeat(2000)) }
                probe.start(PeerId.random())
                waitFor(Duration.ofSeconds(60)) { ingest.sessions.firstOrNull()?.any { it.hasSnapshotEnd() } == true }
                assertThat(ingest.sessions).hasSize(1)
            }
        }
    }

    @Test
    fun `nothing is buffered before the probe attaches`() {
        val protocol = "/test/reqresp/1"
        val unreachable = ServerSocket(0).use { "127.0.0.1:${it.localPort}" }
        XrayProbe(unreachable, "jvm-libp2p-test", XrayProbe.MIN_BUFFERED_BYTES).use { probe ->
            Hosts(Net.MPLEX, probe, listOf(reqResp(protocol, request = ByteArray(4 shl 20))), listOf(reqResp(protocol))).use { hosts ->
                probe.start(hosts.probed.peerId)
                hosts.connect()
                hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                assertThat(probe.bufferedBytes).isZero()
                assertThat(probe.dropped).isZero()
            }
        }
    }

    @Test
    fun `a backend that stops reading is dropped and the buffer stays bounded`() {
        val protocol = "/test/reqresp/1"
        val maxBytes = XrayProbe.MIN_BUFFERED_BYTES
        val requester = ReqResp(ByteArray(2 shl 20) { it.toByte() })
        FakeIngest(stalledSessions = 1).use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test", maxBytes, Duration.ofMillis(500)).use { probe ->
                Hosts(Net.MPLEX, probe, listOf(reqResp(protocol, requester)), listOf(reqResp(protocol))).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                    hosts.connect()

                    val maxSeen = AtomicLong()
                    val sampler = thread(isDaemon = true) {
                        while (!Thread.currentThread().isInterrupted) maxSeen.accumulateAndGet(probe.bufferedBytes, ::maxOf)
                    }
                    // keep traffic going until the write watchdog drops the stalled session
                    val deadline = System.currentTimeMillis() + 30_000
                    while (ingest.sessions.size < 2 && System.currentTimeMillis() < deadline) {
                        hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                    }
                    sampler.interrupt()
                    sampler.join()
                    waitFor { ingest.sessions.size == 2 && ingest.sessions[1].any { it.hasSnapshotEnd() } }
                    assertThat(probe.dropped).isPositive()
                    assertThat(maxSeen.get()).isPositive().isLessThanOrEqualTo(maxBytes)

                    // capture works again after the resync
                    requester.request = "after".toByteArray()
                    hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                    waitFor { ingest.decoded().bytes(protocol, Direction.DIRECTION_OUT).any { it.contentEquals(requester.request) } }
                }
            }
        }
    }

    @Test
    fun `close stops capturing and frees the buffer`() {
        val protocol = "/test/reqresp/1"
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                Hosts(Net.MPLEX, probe, listOf(reqResp(protocol, request = ByteArray(1 shl 20))), listOf(reqResp(protocol))).use { hosts ->
                    probe.start(hosts.probed.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                    hosts.connect()
                    probe.close()

                    hosts.newStream<CompletableFuture<ByteArray>>(protocol).get(10, TimeUnit.SECONDS)
                    assertThat(probe.bufferedBytes).isZero()
                    Thread.sleep(500)
                    assertThat(ingest.sessions).hasSize(1)
                    assertThat(ingest.applied).noneMatch { it.hasStreamChunk() }
                }
            }
        }
    }

    @Test
    fun `no sink outlives close, even when close races start`() {
        fun sinkThreads() = Thread.getAllStackTraces().keys.filter { it.name == "xray-ingest-sink" && it.isAlive }.toSet()
        val before = sinkThreads()
        FakeIngest().use { ingest ->
            repeat(100) { i ->
                val probe = XrayProbe(ingest.address, "jvm-libp2p-test")
                val go = CountDownLatch(1)
                val starter = thread {
                    go.await()
                    try {
                        probe.start(PeerId.random())
                    } catch (ignored: IllegalStateException) {
                        // close won
                    }
                }
                go.countDown()
                // close at different points: before start, while the sink connects, after it attached
                Thread.sleep(i % 10L)
                probe.close()
                starter.join()
            }
            assertThat(sinkThreads() - before).isEmpty()
        }
    }

    @Test
    fun `ingest host is resolved on every connect attempt`() {
        FakeIngest().use { ingest ->
            XrayProbe("xray.invalid:${ingest.server.localPort}", "jvm-libp2p-test").use { probe ->
                val attempts = AtomicInteger()
                probe.resolveAddress = { host, port ->
                    if (attempts.incrementAndGet() < 3) {
                        InetSocketAddress.createUnresolved(host, port)
                    } else {
                        InetSocketAddress(InetAddress.getLoopbackAddress(), port)
                    }
                }
                probe.start(PeerId.random())
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                assertThat(attempts.get()).isEqualTo(3)
            }
        }
    }

    @Test
    fun `probe reconnects when the backend drops an idle connection`() {
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                probe.start(PeerId.random())
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()

                // nothing is emitted from here on, so the probe never writes to the dropped connection
                ingest.current!!.close()
                waitFor { ingest.sessions.size == 2 && ingest.sessions[1].any { it.hasSnapshotEnd() } }
            }
        }
    }

    /**
     * Manual end-to-end run against a real xray backend (`xray --ingest=<XRAY_INGEST>`):
     * exchanges gossip between a probed host and a peer over TCP and QUIC for XRAY_E2E_SECONDS.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "XRAY_INGEST", matches = ".+")
    fun `e2e against xray backend`() {
        val seconds = System.getenv("XRAY_E2E_SECONDS")?.toLong() ?: 30
        val port = Random().nextInt(20_000) + 20_000
        val addrs = listOf("/ip4/127.0.0.1/tcp/$port", "/ip4/127.0.0.1/udp/$port/quic-v1")
        val gossips = List(3) { Gossip() }
        XrayProbe(System.getenv("XRAY_INGEST"), "jvm-libp2p/xray-e2e").use { probe ->
            val probed = host {
                net(Net.QUIC)
                protocols { +gossips[0] }
                probe.install(this)
            }
            val peers = addrs.mapIndexed { i, addr ->
                host {
                    if (addr.contains("quic")) net(Net.QUIC)
                    network { listen(addr) }
                    protocols { +gossips[i + 1] }
                }
            }
            val hosts = listOf(probed) + peers
            try {
                hosts.forEach { it.start().get(5, TimeUnit.SECONDS) }
                probe.start(probed.peerId)
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                gossips.forEach { it.subscribe(Subscriber { }, topic) }
                peers.zip(addrs).forEach { (peer, addr) ->
                    probed.network.connect(peer.peerId, Multiaddr(addr)).get(10, TimeUnit.SECONDS)
                }
                val publishers = gossips.map { it.createPublisher(null) }
                val end = System.currentTimeMillis() + seconds * 1000
                var i = 0
                while (System.currentTimeMillis() < end) {
                    publishers.forEachIndexed { idx, p -> p.publish(ByteArray(200) { (i + idx).toByte() }.toByteBuf(), topic) }
                    i++
                    Thread.sleep(200)
                }
                assertThat(probe.dropped).isZero()
            } finally {
                hosts.forEach { it.stop().get(5, TimeUnit.SECONDS) }
            }
        }
    }
}
