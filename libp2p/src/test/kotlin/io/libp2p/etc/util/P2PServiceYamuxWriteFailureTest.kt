package io.libp2p.etc.util

import com.google.protobuf.ByteString
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.StreamHandler
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.crypto.generateKeyPair
import io.libp2p.core.multistream.MultistreamProtocolV1
import io.libp2p.core.security.SecureChannel
import io.libp2p.etc.CONNECTION
import io.libp2p.mux.yamux.YamuxHandler
import io.libp2p.pubsub.gossip.GossipRouter
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.libp2p.tools.TestChannel
import io.libp2p.transport.implementation.ConnectionOverNetty
import io.libp2p.transport.implementation.StreamOverNetty
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import pubsub.pb.Rpc
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Our outbound gossip stream over yamux, where the remote withholds window updates until a write
 * overflows the stream's send buffer
 */
class P2PServiceYamuxWriteFailureTest {

    private val initialWindowSize = 300
    private val maxBufferedConnectionWrites = 512

    private val router: GossipRouter = GossipRouterBuilder().build()
    private val yamux = YamuxHandler(
        MultistreamProtocolV1,
        256,
        null,
        StreamHandler { CompletableFuture.completedFuture(Unit) },
        true,
        maxBufferedConnectionWrites,
        42,
        initialWindowSize
    )
    private val connection = TestChannel("connection", true, yamux)

    @AfterEach
    fun closeConnection() {
        connection.finishAndReleaseAll()
    }

    @Test
    fun `outbound stream is closed and its peer dropped when a write to it overflows the yamux send buffer`() {
        val local = generateKeyPair(KeyType.ECDSA)
        val remote = generateKeyPair(KeyType.ECDSA)
        (connection.attr(CONNECTION).get() as ConnectionOverNetty).setSecureSession(
            SecureChannel.Session(PeerId.fromPubKey(local.second), PeerId.fromPubKey(remote.second), remote.second, null)
        )
        val stream = CompletableFuture<Stream>()
        yamux.createStream(
            StreamHandler { s ->
                router.addPeer(s)
                stream.complete(s)
                CompletableFuture.completedFuture(Unit)
            }
        )
        connection.runPendingTasks()
        val channel = (stream.get(5, TimeUnit.SECONDS) as StreamOverNetty).nettyChannel
        waitFor { router.submitOnEventThread { router.activePeers.size == 1 }.get(5, TimeUnit.SECONDS) }
        val peer = router.submitOnEventThread { router.peers.single() }.get(5, TimeUnit.SECONDS)

        // the remote takes the whole send window and gives none back
        assertThat(peer.writeAndFlush(rpcOfSize(initialWindowSize))).isCompleted
        val write = peer.writeAndFlush(rpcOfSize(2 * maxBufferedConnectionWrites))

        assertThat(write).isCompletedExceptionally
        waitFor {
            // the embedded event loop only runs the deregistration of the closed stream when asked to
            connection.runPendingTasks()
            !channel.isRegistered
        }
        waitFor { router.submitOnEventThread { router.peers.isEmpty() }.get(5, TimeUnit.SECONDS) }
    }

    private fun rpcOfSize(size: Int) = Rpc.RPC.newBuilder()
        .addPublish(Rpc.Message.newBuilder().setData(ByteString.copyFrom(ByteArray(size))))
        .build()

    private fun waitFor(predicate: () -> Boolean) {
        repeat(100) {
            if (predicate()) return
            Thread.sleep(50)
        }
        throw TimeoutException("Timeout waiting for condition")
    }
}
