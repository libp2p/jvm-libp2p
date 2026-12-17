package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.ConnectionClosedException
import io.libp2p.core.NoSuchRemoteProtocolException
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.RejectedExecutionException

class SingleOutboundStreamPerPeerTest {

    private inner class Attempt(val time: Long, val conn: Connection, val onReady: (Stream) -> Unit) {
        val opening = CompletableFuture<Unit>()
        val stream = newStream(conn)
    }

    private class ScheduledTask(val time: Long, val task: () -> Unit)

    private val peerId = PeerId.random()

    private var now = 0L
    private val scheduledTasks = mutableListOf<ScheduledTask>()
    private val attempts = mutableListOf<Attempt>()

    /** Opens a stream which the remote peer closes as soon as it is negotiated */
    private var remoteClosesNegotiatedStreams = false

    /** Like a router executor which was shut down */
    private var schedulerRejects = false

    private val outboundStreams: SingleOutboundStreamPerPeer = SingleOutboundStreamPerPeer(
        { delay, task ->
            if (schedulerRejects) throw RejectedExecutionException()
            scheduledTasks += ScheduledTask(now + delay.toMillis(), task)
        },
        { now }
    ) { conn, onReady ->
        val attempt = Attempt(now, conn, onReady)
        attempts += attempt
        // Keeps a test stuck in a reopen loop from overflowing the stack
        if (remoteClosesNegotiatedStreams && attempts.size <= MAX_ATTEMPTS) {
            streamReady()
            streamDropped()
        }
        attempt.opening
    }

    private val attemptTimes get() = attempts.map { it.time }
    private val openedOn get() = attempts.map { it.conn }

    /** The stream of an attempt, the last one by default, is negotiated and handed to the router */
    private fun streamReady(index: Int = attempts.lastIndex) = attempts[index].let { it.onReady(it.stream) }

    /** The router dropped the peer together with the stream of an attempt, the last one by default */
    private fun streamDropped(preferredConnection: Connection? = null, index: Int = attempts.lastIndex) =
        outboundStreams.streamDropped(attempts[index].stream, preferredConnection)

    private fun openFails(index: Int, err: Throwable = RuntimeException("Stream reset")) {
        attempts[index].opening.completeExceptionally(err)
    }

    @Test
    fun `opens a stream over the first connection to a peer only`() {
        val conn1 = newConnection()
        val conn2 = newConnection()

        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)

        assertThat(openedOn).containsExactly(conn1)
    }

    @Test
    fun `reopens the stream the router dropped over a connection which is still alive`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)
        streamReady()

        conn1.close()
        streamDropped()

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `reopens the stream over the preferred connection when it is still alive`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)
        streamReady()

        // Without a preferred connection the reopen would go over conn2, the next one in turn
        streamDropped(conn1)

        assertThat(openedOn).containsExactly(conn1, conn1)
    }

    @Test
    fun `reopens the stream over another connection when the preferred one is closed`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)
        streamReady()

        conn2.close()
        streamDropped(conn2)

        assertThat(openedOn).containsExactly(conn1, conn1)
    }

    @Test
    fun `reopens the stream the router dropped before the future of its attempt completed`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)

        // Gossip.initChannel hands the stream to the router, which drops it right away, before the
        // opener future completes on the thread which ran initChannel
        streamReady()
        streamDropped()
        assertThat(openedOn).containsExactly(conn, conn)

        // The first attempt's future completing late doesn't make the second one ready
        attempts[0].opening.complete(Unit)
        streamDropped()
        assertThat(openedOn).containsExactly(conn, conn)

        streamReady()
        now += 60_000
        streamDropped()
        assertThat(openedOn).containsExactly(conn, conn, conn)
    }

    @Test
    fun `doesn't reopen the stream when the router drops the one from before the peer reconnected`() {
        val conn1 = newConnection()
        outboundStreams.handleConnection(conn1)
        streamReady()
        conn1.close()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn2)
        streamReady()

        // The router only now gets to drop the stream opened over conn1
        streamDropped(index = 0)

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `doesn't reopen the stream when the router drops another stream to the peer`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)
        streamReady()

        // Like a gossip stream opened through Host.newStream
        outboundStreams.streamDropped(newStream(conn), null)

        assertThat(openedOn).containsExactly(conn)
    }

    @Test
    fun `reopens the stream when the router drops the stream it kept after rejecting ours`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)
        streamReady()

        // The router had a stream of ours from before, rejected the new one and drops the old one
        // before the close of the new one went through
        val kept = newStream(conn)
        outboundStreams.streamRejected(attempts[0].stream, kept)
        outboundStreams.streamDropped(kept, null)

        assertThat(openedOn).containsExactly(conn, conn)
    }

    @Test
    fun `doesn't count the drop of the stream the router kept as a short-lived one of ours`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)
        openFails(0)
        streamReady()

        // The kept stream predates ours, so its drop right after doesn't extend the failure streak
        val kept = newStream(conn)
        outboundStreams.streamRejected(attempts[1].stream, kept)
        outboundStreams.streamDropped(kept, null)

        assertThat(attemptTimes).containsExactly(0, 0, 0)
        assertThat(scheduledTasks).isEmpty()
    }

    @Test
    fun `retries a stream the router couldn't be handed once it was ready`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)

        streamReady()
        openFails(0)

        assertThat(openedOn).containsExactly(conn, conn)
    }

    @Test
    fun `doesn't take the stream the router kept for another stream it rejected`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)
        streamReady()

        val kept = newStream(conn)
        outboundStreams.streamRejected(newStream(conn), kept)
        outboundStreams.streamDropped(kept, null)
        assertThat(openedOn).containsExactly(conn)

        streamDropped()
        assertThat(openedOn).containsExactly(conn, conn)
    }

    @Test
    fun `opens the stream once a peer which didn't support the protocol opens one to us`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)
        openFails(0, CompletionException(NoSuchRemoteProtocolException("")))
        outboundStreams.handleConnection(newConnection())
        assertThat(openedOn).containsExactly(conn1)

        // Over the connection carrying the peer's stream rather than conn2, the next one in turn
        outboundStreams.inboundStreamReady(newStream(conn1))

        assertThat(openedOn).containsExactly(conn1, conn1)
    }

    @Test
    fun `retries the stream refused by a peer which opened one to us meanwhile`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)

        // The peer registered the protocol, and its stream over conn2 beat the refusal over conn1
        outboundStreams.inboundStreamReady(newStream(conn2))
        openFails(0, CompletionException(NoSuchRemoteProtocolException("")))

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `doesn't open a second stream when the peer opens one to us`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)

        outboundStreams.inboundStreamReady(newStream(conn))
        assertThat(attempts).hasSize(1)

        streamReady()
        outboundStreams.inboundStreamReady(newStream(conn))
        assertThat(attempts).hasSize(1)

        streamDropped()
        openFails(1)
        assertThat(scheduledTasks).hasSize(1)
        outboundStreams.inboundStreamReady(newStream(conn))
        assertThat(attempts).hasSize(2)

        runNextScheduledTask()
        assertThat(attempts).hasSize(3)
    }

    @Test
    fun `doesn't open a second stream when the peer is dropped while the stream is being opened`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)

        conn1.close()
        streamDropped()
        openFails(0, ConnectionClosedException())

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `doesn't open a second stream when the peer is dropped while the stream is being reopened`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)

        conn1.close()
        openFails(0, ConnectionClosedException())
        streamDropped()

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `doesn't reopen the stream when there is no connection left`() {
        val conn = newConnection()
        outboundStreams.handleConnection(conn)
        streamReady()

        conn.close()
        streamDropped()

        assertThat(openedOn).containsExactly(conn)
    }

    @Test
    fun `reopens a stream which died mid-negotiation on a connection still alive`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)
        assertThat(openedOn).containsExactly(conn1)

        conn1.close()
        openFails(0, ConnectionClosedException())

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `reopens the stream over another connection than the one it failed on`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn1)
        outboundStreams.handleConnection(conn2)

        // conn1 is still open, like a duplicate connection the remote peer is tearing down
        openFails(0)
        assertThat(openedOn).containsExactly(conn1, conn2)

        openFails(1)
        runNextScheduledTask()
        assertThat(openedOn).containsExactly(conn1, conn2, conn1)
    }

    @Test
    fun `tries every connection in turn while reopening the stream keeps failing`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        val conn3 = newConnection()
        listOf(conn1, conn2, conn3).forEach { outboundStreams.handleConnection(it) }

        // conn1 and conn2 are still open, like duplicate connections the remote peer is tearing down
        repeat(3) {
            openFails(attempts.lastIndex)
            runNextScheduledTask()
        }

        assertThat(openedOn).containsExactly(conn1, conn2, conn3, conn1)
    }

    @Test
    fun `moves on to the next connection when the last one used is gone already`() {
        val conn1 = newConnection()
        val conn2 = newConnection()
        val conn3 = newConnection()
        listOf(conn1, conn2, conn3).forEach { outboundStreams.handleConnection(it) }
        openFails(0)
        streamReady()
        assertThat(openedOn).containsExactly(conn1, conn2)

        // The connection is forgotten before the router drops the stream
        now += 60_000
        conn2.close()
        streamDropped()

        assertThat(openedOn).containsExactly(conn1, conn2, conn3)
    }

    @Test
    fun `opens the stream over a new connection straight away while a retry waits`() {
        val conn1 = newConnection()
        outboundStreams.handleConnection(conn1)
        repeat(2) { openFails(attempts.lastIndex) }
        assertThat(scheduledTasks.map { it.time }).containsExactly(1_000)

        now = 500
        val conn2 = newConnection()
        outboundStreams.handleConnection(conn2)
        assertThat(openedOn).containsExactly(conn1, conn1, conn2)

        // The retry which was waiting is stale
        runScheduledTasksUntil(1_000)
        assertThat(attempts).hasSize(3)

        // The new attempt is part of the same streak of failures
        openFails(attempts.lastIndex)
        runNextScheduledTask()
        assertThat(attemptTimes).containsExactly(0, 0, 500, 3_000)
    }

    @Test
    fun `opens the stream over a new connection after the previous one closed unnoticed`() {
        val conn1CloseFuture = LateCallbacksFuture()
        val conn1 = newConnection(conn1CloseFuture)
        outboundStreams.handleConnection(conn1)

        // conn1 is closed but its close callbacks haven't run yet, so it is still listed for the peer
        conn1CloseFuture.complete(Unit)
        openFails(0, ConnectionClosedException())
        assertThat(attempts).hasSize(1)

        val conn2 = newConnection()
        outboundStreams.handleConnection(conn2)
        conn1CloseFuture.runCallbacks()

        assertThat(openedOn).containsExactly(conn1, conn2)
    }

    @Test
    fun `opens the stream over a new connection after a retry couldn't be scheduled`() {
        remoteClosesNegotiatedStreams = true
        schedulerRejects = true
        val conn1 = newConnection()
        outboundStreams.handleConnection(conn1)
        assertThat(openedOn).containsExactly(conn1, conn1)

        val conn2 = newConnection()
        outboundStreams.handleConnection(conn2)

        assertThat(openedOn).containsExactly(conn1, conn1, conn2)
    }

    @Test
    fun `reopens a stream the router dropped long after it was negotiated`() {
        outboundStreams.handleConnection(newConnection())
        streamReady()

        now += 60_000
        streamDropped()

        assertThat(attemptTimes).containsExactly(0, 60_000)
    }

    @Test
    fun `retries an attempt whose future completed without its stream being ready`() {
        outboundStreams.handleConnection(newConnection())
        attempts[0].opening.complete(Unit)

        assertThat(attemptTimes).containsExactly(0, 0)
    }

    @Test
    fun `doesn't reopen the stream to a peer which doesn't support the protocol`() {
        outboundStreams.handleConnection(newConnection())

        openFails(0, CompletionException(NoSuchRemoteProtocolException("")))
        runScheduledTasksUntil(600_000)
        outboundStreams.handleConnection(newConnection())

        assertThat(attempts).hasSize(1)
        assertThat(scheduledTasks).isEmpty()
    }

    @Test
    fun `backs off reopening the stream a peer keeps closing`() {
        remoteClosesNegotiatedStreams = true
        outboundStreams.handleConnection(newConnection())

        runScheduledTasksUntil(120_000)

        assertThat(attemptTimes).containsExactly(0, 0, 1_000, 3_000, 7_000, 15_000, 31_000, 61_000, 91_000)
    }

    @Test
    fun `backs off reopening a stream which keeps failing to open`() {
        outboundStreams.handleConnection(newConnection())

        repeat(4) {
            openFails(attempts.lastIndex)
            runNextScheduledTask()
        }

        assertThat(attemptTimes).containsExactly(0, 0, 1_000, 3_000, 7_000)
    }

    @Test
    fun `resets the backoff once a stream stayed open`() {
        remoteClosesNegotiatedStreams = true
        outboundStreams.handleConnection(newConnection())
        runScheduledTasksUntil(3_000)
        assertThat(attemptTimes).containsExactly(0, 0, 1_000, 3_000)

        remoteClosesNegotiatedStreams = false
        runScheduledTasksUntil(7_000)
        assertThat(attemptTimes).containsExactly(0, 0, 1_000, 3_000, 7_000)

        // Stays open for SHORT_LIVED_STREAM
        streamReady()
        now += SingleOutboundStreamPerPeer.SHORT_LIVED_STREAM.toMillis()
        remoteClosesNegotiatedStreams = true
        streamDropped()
        runScheduledTasksUntil(now + 1_000)

        assertThat(attemptTimes).containsExactly(0, 0, 1_000, 3_000, 7_000, 17_000, 17_000, 18_000)
    }

    @Test
    fun `stops reopening once the peer has no connection left`() {
        remoteClosesNegotiatedStreams = true
        val conn = newConnection()
        outboundStreams.handleConnection(conn)
        assertThat(scheduledTasks).hasSize(1)

        conn.close()
        runScheduledTasksUntil(600_000)

        assertThat(attempts).hasSize(2)
    }

    @Test
    fun `drops the backoff of a peer which disconnected`() {
        remoteClosesNegotiatedStreams = true
        val conn1 = newConnection()
        outboundStreams.handleConnection(conn1)
        runScheduledTasksUntil(3_000)
        conn1.close()

        // The retry scheduled at 7s for the first connection doesn't open a stream
        runScheduledTasksUntil(10_000)
        outboundStreams.handleConnection(newConnection())
        runScheduledTasksUntil(11_000)

        assertThat(attemptTimes).containsExactly(0, 0, 1_000, 3_000, 10_000, 10_000, 11_000)
    }

    private fun runNextScheduledTask() {
        val next = scheduledTasks.minByOrNull { it.time } ?: return
        scheduledTasks -= next
        now = next.time
        next.task()
    }

    private fun runScheduledTasksUntil(time: Long) {
        while (true) {
            val next = scheduledTasks.filter { it.time <= time }.minByOrNull { it.time } ?: break
            scheduledTasks -= next
            now = next.time
            next.task()
        }
        now = time
    }

    private fun newConnection(closeFuture: CompletableFuture<Unit> = CompletableFuture()): Connection =
        mockk {
            every { secureSession().remoteId } returns peerId
            every { closeFuture() } returns closeFuture
            every { close() } answers {
                closeFuture.complete(Unit)
                closeFuture
            }
        }

    /**
     * Is done as soon as it is completed, like the close future of a connection, but only runs the
     * callbacks added with [thenRun] once [runCallbacks] is called.
     */
    private class LateCallbacksFuture : CompletableFuture<Unit>() {
        private val callbacks = CompletableFuture<Unit>()

        override fun thenRun(action: Runnable): CompletableFuture<Void> = callbacks.thenRun(action)

        fun runCallbacks() {
            callbacks.complete(Unit)
        }
    }

    private fun newStream(conn: Connection): Stream {
        val closeFuture = CompletableFuture<Unit>()
        return mockk {
            every { remotePeerId() } returns peerId
            every { connection } returns conn
            every { closeFuture() } returns closeFuture
            every { close() } answers {
                closeFuture.complete(Unit)
                closeFuture
            }
        }
    }

    companion object {
        private const val MAX_ATTEMPTS = 100
    }
}
