package io.libp2p.etc.util

import io.libp2p.core.Stream
import io.libp2p.etc.STREAM
import io.libp2p.tools.TestStreamChannel
import io.libp2p.tools.schedulers.ControlledExecutorServiceImpl
import io.libp2p.tools.schedulers.TimeControllerImpl
import io.mockk.every
import io.mockk.mockk
import io.netty.channel.ChannelHandlerContext
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService

class P2PServiceStreamHandlerTest {

    private val service = TestService(
        ControlledExecutorServiceImpl().also { it.setTimeController(TimeControllerImpl()) }
    )

    private class TestService(executor: ScheduledExecutorService) : P2PService(executor) {
        override fun initChannel(streamHandler: StreamHandler) {}
        override fun pollOutboundMessage(peer: PeerHandler): MessageAndPromise? = null
        override fun onPeerActive(peer: PeerHandler) {}
        override fun onPeerDisconnected(peer: PeerHandler) {}
        override fun onInbound(peer: PeerHandler, msg: Any) {}

        // Overrides handlerAdded with the signature it has always had, without calling super
        inner class NoSuperHandler(stream: Stream) : StreamHandler(stream) {
            override fun handlerAdded(ctx: ChannelHandlerContext?) {}
        }
    }

    @Test
    fun `a stream handler not calling super on handlerAdded still sees its channel close`() {
        val channel = TestStreamChannel<Unit>(initiator = true)
        val handler = service.NoSuperHandler(channel.attr(STREAM).get())
        channel.pipeline().addLast(handler)
        assertThat(handler.isChannelClosed).isFalse

        channel.close()

        assertThat(handler.isChannelClosed).isTrue
    }

    @Test
    fun `a stream not backed by a Netty channel is closed once its close future is done`() {
        val closeFuture = CompletableFuture<Unit>()
        val handler = service.StreamHandler(mockk { every { closeFuture() } returns closeFuture })
        assertThat(handler.isChannelClosed).isFalse

        closeFuture.complete(Unit)

        assertThat(handler.isChannelClosed).isTrue
    }
}
