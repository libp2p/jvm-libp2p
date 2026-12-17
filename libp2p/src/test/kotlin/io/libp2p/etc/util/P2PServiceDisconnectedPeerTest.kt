package io.libp2p.etc.util

import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.tools.schedulers.ControlledExecutorServiceImpl
import io.libp2p.tools.schedulers.TimeControllerImpl
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import java.util.concurrent.ScheduledExecutorService

/**
 * A semi-duplex peer is served by two streams and is dropped as soon as the first of them closes.
 * Callbacks of the other stream can already be queued on the event thread behind that disconnect,
 * and whatever they do is keyed by a peer handler that nothing will clean up again. They must
 * therefore do nothing at all.
 */
class P2PServiceDisconnectedPeerTest {

    private val peerId = PeerId.random()
    private val service = RecordingService(
        ControlledExecutorServiceImpl().also { it.setTimeController(TimeControllerImpl()) }
    )

    private class RecordingService(executor: ScheduledExecutorService) : P2PServiceSemiDuplex(executor) {
        val activated = mutableListOf<PeerHandler>()
        val inbound = mutableListOf<Any>()
        val dropped = mutableListOf<Any>()
        val disconnected = mutableListOf<PeerHandler>()
        val released = mutableListOf<PeerHandler>()
        val idReleased = mutableListOf<PeerHandler>()
        val teardown = mutableListOf<String>()
        var failOnDisconnect = false
        var failOnClose = false
        var failOnRelease = false
        var failOnIdRelease = false

        override fun initChannel(streamHandler: StreamHandler) {}
        override fun pollOutboundMessage(peer: PeerHandler): MessageAndPromise? = null
        override fun onPeerActive(peer: PeerHandler) {
            activated += peer
        }
        override fun onInbound(peer: PeerHandler, msg: Any) {
            inbound += msg
        }
        override fun onInboundDropped(peer: PeerHandler, msg: Any) {
            dropped += msg
        }
        override fun onPeerDisconnected(peer: PeerHandler) {
            teardown += "disconnected"
            if (failOnDisconnect) throw RuntimeException("disconnect callback failed")
            disconnected += peer
        }
        override fun closePeerStreams(peer: PeerHandler) {
            super.closePeerStreams(peer)
            if (failOnClose) throw RuntimeException("close failed")
        }
        override fun releasePeerState(peer: PeerHandler) {
            released += peer
            teardown += "released"
            if (failOnRelease) throw RuntimeException("release failed")
        }
        override fun releasePeerIdState(peer: PeerHandler) {
            idReleased += peer
            teardown += "idReleased"
            if (failOnIdRelease) throw RuntimeException("id release failed")
        }

        fun addStream(stream: Stream): StreamHandler = StreamHandler(stream).also { streamAdded(it) }
        fun activate(streamHandler: StreamHandler) = streamActive(streamHandler)
        fun deliver(streamHandler: StreamHandler, msg: Any) = streamInbound(streamHandler, msg)
        fun close(streamHandler: StreamHandler) = streamDisconnected(streamHandler)
    }

    private fun stream(initiator: Boolean): Stream = mockk(relaxed = true) {
        every { remotePeerId() } returns peerId
        every { isInitiator } returns initiator
    }

    @Test
    fun `a message read from the other stream after the peer was dropped is reported, not processed`() {
        val ourStream = service.addStream(stream(initiator = true))
        val peerStream = service.addStream(stream(initiator = false))
        service.deliver(peerStream, "first")

        service.close(ourStream)
        service.deliver(peerStream, "late")

        assertThat(service.inbound).containsExactly("first")
        // Reported rather than silently swallowed, so the drop is countable.
        assertThat(service.dropped).containsExactly("late")
        assertThat(service.peers).isEmpty()
    }

    @Test
    fun `the other stream becoming active after the peer was dropped does not bring it back`() {
        val peerStream = service.addStream(stream(initiator = false))
        val ourStream = service.addStream(stream(initiator = true))

        service.close(peerStream)
        service.activate(ourStream)

        assertThat(service.activated).isEmpty()
        assertThat(service.activePeers).isEmpty()
        assertThat(service.peers).isEmpty()
    }

    @Test
    fun `dropping the peer closes a stream that has not become active yet`() {
        // A stream has no handler context until it becomes active, and the peer can be dropped
        // before that, so closing the context is not enough to get rid of the stream.
        val peerStream = stream(initiator = false)
        val ourStream = stream(initiator = true)
        val peerStreamHandler = service.addStream(peerStream)
        service.addStream(ourStream)

        service.close(peerStreamHandler)

        verify { ourStream.close() }
    }

    @Test
    fun `peer state is released for every stream that closes, and the peer is reported gone once`() {
        val ourStream = service.addStream(stream(initiator = true))
        val peerStream = service.addStream(stream(initiator = false))
        val peer = service.peers.single()

        service.close(ourStream)
        service.close(peerStream)

        assertThat(service.disconnected).containsExactly(peer)
        assertThat(service.released).containsExactly(peer, peer)
    }

    @Test
    fun `the peer is torn down even when the disconnect callback throws`() {
        val peerStream = stream(initiator = false)
        val ourStreamHandler = service.addStream(stream(initiator = true))
        service.addStream(peerStream)
        val peer = service.peers.single()
        service.failOnDisconnect = true

        assertThatThrownBy { service.close(ourStreamHandler) }.hasMessage("disconnect callback failed")

        verify { peerStream.close() }
        assertThat(service.released).containsExactly(peer)
        // State keyed by peer id goes too, or a reconnect would inherit it.
        assertThat(service.idReleased).containsExactly(peer)
        assertThat(service.peers).isEmpty()
        assertThat(service.peerIdToPeerHandlerMap).isEmpty()
    }

    @Test
    fun `peer id state is released before the peer is reported gone even when releasing its state throws`() {
        // The disconnect callback can bring the peer back straight away, which must not inherit
        // what was keyed by its peer id
        val ourStreamHandler = service.addStream(stream(initiator = true))
        service.addStream(stream(initiator = false))
        val peer = service.peers.single()
        service.failOnRelease = true

        assertThatThrownBy { service.close(ourStreamHandler) }.hasMessage("release failed")

        assertThat(service.teardown).containsExactly("released", "idReleased", "disconnected")
        assertThat(service.idReleased).containsExactly(peer)
        assertThat(service.disconnected).containsExactly(peer)
    }

    @Test
    fun `peer state is released and the peer reported gone even when closing its streams throws`() {
        // Left behind, the dead handler stays in the service until the other stream closes, and for
        // good if the failed close left it open
        val ourStreamHandler = service.addStream(stream(initiator = true))
        service.addStream(stream(initiator = false))
        val peer = service.peers.single()
        service.failOnClose = true

        assertThatThrownBy { service.close(ourStreamHandler) }.hasMessage("close failed")

        assertThat(service.teardown).containsExactly("released", "idReleased", "disconnected")
        assertThat(service.released).containsExactly(peer)
        assertThat(service.disconnected).containsExactly(peer)
    }

    @Test
    fun `the peer is reported gone even when releasing its peer id state throws`() {
        val ourStreamHandler = service.addStream(stream(initiator = true))
        service.addStream(stream(initiator = false))
        val peer = service.peers.single()
        service.failOnIdRelease = true

        assertThatThrownBy { service.close(ourStreamHandler) }.hasMessage("id release failed")

        assertThat(service.teardown).containsExactly("released", "idReleased", "disconnected")
        assertThat(service.released).containsExactly(peer)
        assertThat(service.disconnected).containsExactly(peer)
    }

    @Test
    fun `a teardown step failing after another one does not hide the earlier failure`() {
        // The earlier one may be what left a stream open
        val ourStreamHandler = service.addStream(stream(initiator = true))
        service.addStream(stream(initiator = false))
        service.failOnClose = true
        service.failOnDisconnect = true

        val thrown = catchThrowable { service.close(ourStreamHandler) }

        assertThat(thrown).hasMessage("close failed")
        assertThat(thrown.suppressed).singleElement().extracting { it.message }.isEqualTo("disconnect callback failed")
        assertThat(service.teardown).containsExactly("released", "idReleased", "disconnected")
    }

    @Test
    fun `the second close of a dropped peer does not release the peer id state it reconnected with`() {
        val ourStream = service.addStream(stream(initiator = true))
        val peerStream = service.addStream(stream(initiator = false))
        val peer = service.peers.single()
        service.close(ourStream)

        // The peer is back under a new handler while the old one still has a stream to close.
        service.addStream(stream(initiator = false))
        service.close(peerStream)

        // Released for the handler that went, and not again for the one that took its place.
        assertThat(service.idReleased).containsExactly(peer)
    }

    @Test
    fun `the last stream of a dropped peer does not unregister the peer it reconnected as`() {
        val ourStream = service.addStream(stream(initiator = true))
        val peerStream = service.addStream(stream(initiator = false))
        service.close(ourStream)

        service.addStream(stream(initiator = false))
        val reconnected = service.peers.single()
        service.close(peerStream)

        assertThat(service.peers).containsExactly(reconnected)
        assertThat(service.peerIdToPeerHandlerMap).containsEntry(peerId, reconnected)
    }

    @Test
    fun `a peer whose streams never closed is served normally`() {
        val ourStream = service.addStream(stream(initiator = true))
        val peerStream = service.addStream(stream(initiator = false))

        service.activate(ourStream)
        service.deliver(peerStream, "message")

        assertThat(service.activated).hasSize(1)
        assertThat(service.inbound).containsExactly("message")
        assertThat(service.disconnected).isEmpty()
        assertThat(service.released).isEmpty()
    }
}
