package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.PeerId
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture

class SingleOutboundStreamPerPeerTest {

    private val peerId = PeerId.random()
    private val openAttempts = mutableListOf<Pair<Connection, CompletableFuture<Unit>>>()
    private val outboundStreams = SingleOutboundStreamPerPeer { conn ->
        CompletableFuture<Unit>().also { openAttempts += conn to it }
    }

    private val openedOn get() = openAttempts.map { it.first }

    private fun openSucceeds(index: Int) {
        openAttempts[index].second.complete(Unit)
        outboundStreams.streamReady(peerId)
    }

    private fun openFails(index: Int, message: String) {
        openAttempts[index].second.completeExceptionally(RuntimeException(message))
    }

    private class TestConnection(peerId: PeerId) {
        val closeFuture = CompletableFuture<Unit>()
        val connection = mockk<Connection> {
            every { secureSession().remoteId } returns peerId
            every { closeFuture() } returns closeFuture
        }

        fun close() = closeFuture.complete(Unit)
    }

    @Test
    fun `opens a stream over the first connection to a peer only`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)

        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)

        assertThat(openedOn).containsExactly(conn1.connection)
    }

    @Test
    fun `reopens the stream over a connection which is still alive`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)
        openSucceeds(0)

        conn1.close()
        outboundStreams.reopenStream(peerId)

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `reopens the stream over the preferred connection when it is still alive`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)
        openSucceeds(0)

        outboundStreams.reopenStream(peerId, conn2.connection)

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `reopens the stream over another connection when the preferred one is closed`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)
        openSucceeds(0)

        conn2.close()
        outboundStreams.reopenStream(peerId, conn2.connection)

        assertThat(openedOn).containsExactly(conn1.connection, conn1.connection)
    }

    @Test
    fun `reopens the stream when the peer is dropped once the stream is ready but before its future completes`() {
        val conn = TestConnection(peerId)
        outboundStreams.handleConnection(conn.connection)

        outboundStreams.streamReady(peerId)
        outboundStreams.reopenStream(peerId)

        assertThat(openedOn).containsExactly(conn.connection, conn.connection)
    }

    @Test
    fun `doesn't open a second stream when the peer is dropped while the stream is being opened`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)

        conn1.close()
        outboundStreams.reopenStream(peerId)
        openFails(0, "Connection closed")

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `doesn't open a second stream when the peer is dropped while the stream is being reopened`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)

        conn1.close()
        openFails(0, "Connection closed")
        outboundStreams.reopenStream(peerId)

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `doesn't reopen the stream when there is no connection left`() {
        val conn = TestConnection(peerId)
        outboundStreams.handleConnection(conn.connection)
        openSucceeds(0)

        conn.close()
        outboundStreams.reopenStream(peerId)

        assertThat(openedOn).containsExactly(conn.connection)
    }

    @Test
    fun `reopens the stream over another connection when its connection closes while opening it`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)

        conn1.close()
        openFails(0, "Connection closed")

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `gives up when the stream fails to open over a connection which is still alive`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)

        openFails(0, "Protocol not supported")

        assertThat(openedOn).containsExactly(conn1.connection)
    }
}
