package io.libp2p.pubsub.gossip

import io.libp2p.core.Host
import io.libp2p.core.P2PChannel
import io.libp2p.core.Stream
import io.libp2p.core.dsl.ProtocolsBuilder
import io.libp2p.core.dsl.host
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolDescriptor
import io.libp2p.core.mux.StreamMuxerProtocol
import io.libp2p.protocol.Ping
import io.libp2p.pubsub.PubsubProtocol
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.security.noise.NoiseXXSecureChannel
import io.libp2p.transport.tcp.TcpTransport
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.util.ReferenceCountUtil
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Checks how often gossip reopens its outbound stream to a peer which doesn't let it stay open.
 */
class GossipOutboundStreamTest {

    private val router = GossipRouterBuilder().build()
    private val gossip = Gossip(router)
    private val gossipHost = newHost { +gossip }
    private lateinit var remoteHost: Host

    private val streamsOpenedToRemoteHost = AtomicInteger()

    private fun newHost(protocols: ProtocolsBuilder.() -> Unit): Host = host {
        identity { random() }
        transports { add(::TcpTransport) }
        network { listen("/ip4/127.0.0.1/tcp/0") }
        secureChannels { add(::NoiseXXSecureChannel) }
        muxers { +StreamMuxerProtocol.Mplex }
        protocols(protocols)
    }

    private fun startHosts(remoteProtocols: ProtocolsBuilder.() -> Unit) {
        remoteHost = newHost(remoteProtocols)
        gossipHost.start().get(5, TimeUnit.SECONDS)
        remoteHost.start().get(5, TimeUnit.SECONDS)
        remoteHost.addStreamVisitor { if (!it.isInitiator) streamsOpenedToRemoteHost.incrementAndGet() }
    }

    @AfterEach
    fun stopHosts() {
        if (::remoteHost.isInitialized) stopAll(gossipHost, remoteHost) else stopAll(gossipHost)
    }

    @Test
    fun `a second gossip can't be built on the router of another`() {
        // It would take over the router's outbound streams, and the first one would stop
        // reopening its streams
        assertThatThrownBy { Gossip(router) }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `gossip doesn't reopen the stream to a peer which doesn't support it`() {
        startHosts { +Ping() }
        val connection = connect()

        waitFor { streamsOpenedToRemoteHost.get() > 0 }
        // Longer than the first two retries for a stream which failed to open would take
        Thread.sleep(SingleOutboundStreamPerPeer.FIRST_RETRY_DELAY.toMillis() + 500)

        assertThat(streamsOpenedToRemoteHost.get()).isEqualTo(1)
        assertThat(connection.closeFuture()).isNotDone
    }

    @Test
    fun `gossip backs off reopening the stream a peer closes right after negotiating it`() {
        // Like go-libp2p-pubsub does with the streams of a peer it blacklisted
        val negotiatedAtMillis = CopyOnWriteArrayList<Long>()
        startHosts { +ClosingGossipProtocol(negotiatedAtMillis) }
        val connection = connect()
        val firstRetryDelay = SingleOutboundStreamPerPeer.FIRST_RETRY_DELAY.toMillis()

        // The first stream is reopened straight away, the second one after FIRST_RETRY_DELAY
        waitFor { negotiatedAtMillis.size >= 3 }
        assertThat(negotiatedAtMillis[2] - negotiatedAtMillis[1]).isGreaterThanOrEqualTo(firstRetryDelay * 8 / 10)

        // The next one is due 2 * FIRST_RETRY_DELAY after the third. Without a backoff there would
        // be thousands by now.
        Thread.sleep(firstRetryDelay)
        assertThat(negotiatedAtMillis).hasSizeLessThanOrEqualTo(4)
        assertThat(connection.closeFuture()).isNotDone
    }

    @Test
    fun `gossip opens the stream to a peer which didn't support it once the peer opens one to us`() {
        // Like go-libp2p accepting a connection before NewGossipSub registered the protocol
        startHosts { +Ping() }
        val connection = connect()
        waitFor { streamsOpenedToRemoteHost.get() > 0 }
        Thread.sleep(500)
        val remoteRouter = GossipRouterBuilder().build()
        val remoteGossip = Gossip(remoteRouter)
        @Suppress("UNCHECKED_CAST")
        remoteHost.addProtocolHandler(remoteGossip as ProtocolBinding<Any>)

        val remoteConnection = remoteHost.network.connections.single()
        remoteHost.newStream<Unit>(remoteGossip.protocolDescriptor.announceProtocols, remoteConnection)
            .controller.get(5, TimeUnit.SECONDS)

        waitFor {
            remoteRouter.submitOnEventThread {
                remoteRouter.peers.singleOrNull()?.let { it.getInboundHandler() != null && it.getOutboundHandler() != null }
                    ?: false
            }.join()
        }
        assertThat(streamsOpenedToRemoteHost.get()).isEqualTo(2)
        assertThat(connection.closeFuture()).isNotDone
    }

    @Test
    fun `gossip doesn't take another gossip stream to the peer for the one it is opening`() {
        // Holds the negotiation of the first stream gossipHost opens by dropping what it reads
        val heldStream = CompletableFuture<Stream>()
        startHosts { +Gossip() }
        remoteHost.addStreamVisitor { stream ->
            if (!stream.isInitiator && heldStream.complete(stream)) {
                stream.pushHandler(DropInbound())
            }
        }
        val connection = connect()
        heldStream.get(5, TimeUnit.SECONDS)

        // A gossip stream opened by someone else, which the router then drops
        val (otherStream, otherController) =
            gossipHost.newStream<Unit>(gossip.protocolDescriptor.announceProtocols, connection)
        otherController.get(5, TimeUnit.SECONDS)
        Thread.sleep(200)
        otherStream.get().close().get(5, TimeUnit.SECONDS)

        // The stream being opened is still held, well within its negotiation time limit
        Thread.sleep(SingleOutboundStreamPerPeer.FIRST_RETRY_DELAY.toMillis() + 500)
        assertThat(streamsOpenedToRemoteHost.get()).isEqualTo(2)
    }

    @Test
    fun `gossip reopens the stream when the router couldn't be handed it`() {
        // A debug handler which can't be shared fails every stream after the first one
        val failingGossip = Gossip(GossipRouterBuilder().build(), debugGossipHandler = ChannelInboundHandlerAdapter())
        val failingHost = newHost { +failingGossip }
        val negotiated = AtomicInteger()
        startHosts { +ClosingFirstGossipProtocol(negotiated) }
        failingHost.start().get(5, TimeUnit.SECONDS)
        try {
            failingHost.network.connect(remoteHost.peerId, remoteHost.listenAddresses()[0]).get(10, TimeUnit.SECONDS)

            // The first stream is closed by the remote, the second one can't be handed to the router
            // and the third one is opened FIRST_RETRY_DELAY later
            waitFor { negotiated.get() >= 3 }
        } finally {
            failingHost.stop().get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `gossip reopens the stream when handing it to the router fails with an Error`() {
        val failingGossip = Gossip(GossipRouterBuilder().build(), debugGossipHandler = ErrorOnFirstStreamHandler())
        val failingHost = newHost { +failingGossip }
        val negotiated = AtomicInteger()
        startHosts { +AcceptingGossipProtocol(negotiated) }
        failingHost.start().get(5, TimeUnit.SECONDS)
        try {
            failingHost.network.connect(remoteHost.peerId, remoteHost.listenAddresses()[0]).get(10, TimeUnit.SECONDS)

            waitFor { negotiated.get() >= 2 }
        } finally {
            failingHost.stop().get(5, TimeUnit.SECONDS)
        }
    }

    /**
     * Fails adding the first stream to the router with an Error, as Netty asks whether the handler
     * can be shared while adding it to the stream's pipeline
     */
    private class ErrorOnFirstStreamHandler : ChannelInboundHandlerAdapter() {
        private val streams = AtomicInteger()

        override fun isSharable(): Boolean {
            if (streams.incrementAndGet() == 1) throw AssertionError("Test error")
            return true
        }
    }

    /**
     * Accepts gossip streams, closing the first one as soon as it is negotiated
     */
    private class ClosingFirstGossipProtocol(val negotiated: AtomicInteger) : ProtocolBinding<Unit> {
        override val protocolDescriptor =
            ProtocolDescriptor(PubsubProtocol.values().map { it.announceStr })

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
            if (negotiated.incrementAndGet() == 1) ch.close()
            return CompletableFuture.completedFuture(Unit)
        }
    }

    /**
     * Accepts gossip streams and leaves them open, counting the ones opened to it
     */
    private class AcceptingGossipProtocol(val negotiated: AtomicInteger) : ProtocolBinding<Unit> {
        override val protocolDescriptor =
            ProtocolDescriptor(PubsubProtocol.values().map { it.announceStr })

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
            if (!ch.isInitiator) negotiated.incrementAndGet()
            return CompletableFuture.completedFuture(Unit)
        }
    }

    private class DropInbound : ChannelInboundHandlerAdapter() {
        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            ReferenceCountUtil.release(msg)
        }
    }

    private fun connect() =
        gossipHost.network.connect(remoteHost.peerId, remoteHost.listenAddresses()[0]).get(10, TimeUnit.SECONDS)

    /**
     * Accepts gossip streams and closes them as soon as they are negotiated
     */
    private class ClosingGossipProtocol(val negotiatedAtMillis: MutableList<Long>) : ProtocolBinding<Unit> {
        override val protocolDescriptor =
            ProtocolDescriptor(PubsubProtocol.values().map { it.announceStr })

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
            negotiatedAtMillis += TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            ch.close()
            return CompletableFuture.completedFuture(Unit)
        }
    }
}
