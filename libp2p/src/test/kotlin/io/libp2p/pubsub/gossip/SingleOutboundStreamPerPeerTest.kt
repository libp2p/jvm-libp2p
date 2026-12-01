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
        openAttempts.single().second.complete(Unit)

        conn1.close()
        outboundStreams.reopenStream(peerId)

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `doesn't reopen the stream when there is no connection left`() {
        val conn = TestConnection(peerId)
        outboundStreams.handleConnection(conn.connection)
        openAttempts.single().second.complete(Unit)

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
        openAttempts.single().second.completeExceptionally(RuntimeException("Connection closed"))

        assertThat(openedOn).containsExactly(conn1.connection, conn2.connection)
    }

    @Test
    fun `gives up when the stream fails to open over a connection which is still alive`() {
        val conn1 = TestConnection(peerId)
        val conn2 = TestConnection(peerId)
        outboundStreams.handleConnection(conn1.connection)
        outboundStreams.handleConnection(conn2.connection)

        openAttempts.single().second.completeExceptionally(RuntimeException("Protocol not supported"))

        assertThat(openedOn).containsExactly(conn1.connection)
    }
}
