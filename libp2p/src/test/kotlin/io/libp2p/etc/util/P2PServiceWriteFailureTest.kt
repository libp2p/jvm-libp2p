package io.libp2p.etc.util

import io.libp2p.core.PeerId
import io.libp2p.core.StreamNotActiveException
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.crypto.generateKeyPair
import io.libp2p.core.security.SecureChannel
import io.libp2p.etc.util.netty.nettyInitializer
import io.libp2p.pubsub.TestRouter
import io.libp2p.pubsub.gossip.GossipRouter
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.tools.NullTransport
import io.libp2p.tools.TestChannel
import io.libp2p.transport.implementation.ConnectionOverNetty
import io.libp2p.transport.implementation.StreamOverNetty
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.socket.ChannelOutputShutdownException
import io.netty.util.ReferenceCountUtil
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import pubsub.pb.Rpc
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class P2PServiceWriteFailureTest {

    private val routerA = TestRouter("A", GossipRouterBuilder().build())
    private val routerB = TestRouter("B", GossipRouterBuilder().build())
    private val gossipRouterA = routerA.router as GossipRouter
    private val duplexServiceExecutor = Executors.newSingleThreadScheduledExecutor()

    @AfterEach
    fun shutDownExecutor() {
        duplexServiceExecutor.shutdownNow()
    }

    /** Fails every write the way a QUIC stream does once the remote sent STOP_SENDING */
    private class FailingWrites : ChannelOutboundHandlerAdapter() {
        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            ReferenceCountUtil.release(msg)
            promise.setFailure(ChannelOutputShutdownException("STOP_SENDING frame received"))
        }
    }

    @Test
    fun `outbound stream is closed and its peer dropped when a write to it fails`() {
        val connection = routerA.connectSemiDuplex(routerB)
        val outbound = connection.conn1.ch1
        val inbound = connection.conn2.ch2
        waitFor { activePeers() == 1 }
        val peer = gossipRouterA.submitOnEventThread { gossipRouterA.peers.single() }.get(5, TimeUnit.SECONDS)

        outbound.pipeline().addFirst(FailingWrites())
        val write = gossipRouterA.submitOnEventThread { peer.writeAndFlush(emptyRpc()) }.get(5, TimeUnit.SECONDS)

        waitFor { !outbound.isOpen }
        assertThat(write).isCompletedExceptionally
        waitFor { gossipRouterA.submitOnEventThread { gossipRouterA.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
        assertThat(inbound.isOpen).isFalse()
    }

    @Test
    fun `outbound stream is closed and its peer dropped when a queued write to it fails`() {
        val connection = routerA.connectSemiDuplex(routerB)
        val outbound = connection.conn1.ch1
        waitFor { activePeers() == 1 }

        outbound.pipeline().addFirst(FailingWrites())
        // queues a subscription for the peer, which goes out through the backpressure aware pump
        routerA.router.subscribe("topic")

        waitFor { !outbound.isOpen }
        waitFor { gossipRouterA.submitOnEventThread { gossipRouterA.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
    }

    @Test
    fun `stream of a service that is not semi-duplex is closed and its peer dropped when a write to it fails`() {
        val service = DuplexService(duplexServiceExecutor)
        val connection = ConnectionOverNetty(TestChannel("parent", true), NullTransport(), true)
        val remote = generateKeyPair(KeyType.ECDSA)
        connection.setSecureSession(
            SecureChannel.Session(
                PeerId.fromPubKey(generateKeyPair(KeyType.ECDSA).second),
                PeerId.fromPubKey(remote.second),
                remote.second,
                null
            )
        )
        val channel = TestChannel(
            "stream",
            true,
            nettyInitializer { service.addNewStream(StreamOverNetty(it.channel, connection, true)) }
        )
        waitFor { service.submitOnEventThread { service.activePeers.size == 1 }.get(5, TimeUnit.SECONDS) }
        val peer = service.submitOnEventThread { service.peers.single() }.get(5, TimeUnit.SECONDS)

        channel.pipeline().addFirst(FailingWrites())
        val write = service.submitOnEventThread { peer.writeAndFlush(Unpooled.buffer()) }.get(5, TimeUnit.SECONDS)

        waitFor { !channel.isOpen }
        assertThat(write).isCompletedExceptionally
        waitFor { service.submitOnEventThread { service.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
        // a write once the stream is gone fails rather than throws
        val lateWrite = service.submitOnEventThread { peer.writeAndFlush(Unpooled.buffer()) }.get(5, TimeUnit.SECONDS)
        assertThatThrownBy { lateWrite.get() }.hasCauseInstanceOf(StreamNotActiveException::class.java)
    }

    /** A service writing to and reading from the same stream of each peer */
    private class DuplexService(executor: ScheduledExecutorService) : P2PService(executor) {
        override fun initChannel(streamHandler: StreamHandler) = streamHandler.stream.pushHandler(streamHandler)
        override fun pollOutboundMessage(peer: PeerHandler): MessageAndPromise? = null
        override fun onPeerActive(peer: PeerHandler) {}
        override fun onPeerDisconnected(peer: PeerHandler) {}
        override fun onInbound(peer: PeerHandler, msg: Any) {}
    }

    private fun emptyRpc() = Rpc.RPC.getDefaultInstance()

    private fun activePeers() = gossipRouterA.submitOnEventThread { gossipRouterA.activePeers.size }.get(5, TimeUnit.SECONDS)

    private fun waitFor(predicate: () -> Boolean) {
        repeat(100) {
            if (predicate()) return
            Thread.sleep(50)
        }
        throw TimeoutException("Timeout waiting for condition")
    }
}
