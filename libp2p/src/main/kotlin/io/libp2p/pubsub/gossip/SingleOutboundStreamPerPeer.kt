package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.NoSuchRemoteProtocolException
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.etc.types.hasCauseOfType
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * Maintains a single outbound [Stream] per remote peer id, whatever number of [Connection]s
 * there is to that peer.
 *
 * libp2p may hold more than one connection to the same peer - most commonly when both sides dial
 * each other at the same time - while gossipsub, like go-libp2p-pubsub, expects a single outbound
 * stream per peer id. Opening a stream on every connection makes both peers see same-direction
 * duplicates and drop them, which leaves the peering permanently unable to write.
 *
 * [handleConnection] opens a stream when the peer has none, nor any attempt to open one going on.
 * A retry waiting for its delay doesn't count, a new connection opens the stream straight away
 * instead. From then on the stream is reopened over a connection to the peer which is still alive,
 * whenever opening it fails or the router drops the stream ([streamDropped]), until the peer has no
 * alive connection left. A drop of any other stream to the peer, such as one opened before the peer
 * reconnected, is ignored, except for the stream the router kept when it rejected ours
 * ([streamRejected]). A reopen tries the peer's connections in turn, starting after the one the
 * previous attempt was made on, which may well be on its way out without being closed yet.
 *
 * Reopening only once the router has dropped the peer, rather than as soon as our stream closes,
 * matters: dropping the peer closes its inbound stream too, and the remote reopens its outbound
 * stream as a result. If our new stream reached the remote before that close, the remote would
 * pair it with its doomed outbound stream and close it along with it, and both sides would keep
 * reopening and closing each other's new streams. That's also why a reopen goes over the
 * connection which carried the closed inbound stream, when it is still alive: frames of one
 * connection arrive in order, those of different connections don't.
 *
 * Only one stream is opened at a time per peer. [streamOpener] is given the connection and a
 * callback, to be called with the negotiated stream just before it is handed to the router, which
 * ends the attempt: the router may drop the stream right away, and that drop must reopen it. The
 * future it returns only matters when it fails, before the callback was called. A peer not
 * supporting the protocol fails it with [NoSuchRemoteProtocolException], after which the stream
 * isn't opened again until the peer opens a stream of the protocol to us ([inboundStreamReady]). A
 * refusal of an attempt during which the peer did so already is retried instead.
 *
 * A failed open, or a stream dropped less than [SHORT_LIVED_STREAM] after it was ready, counts as a
 * failed attempt. The first one is retried straight away, so that losing the connection carrying
 * the stream doesn't delay gossip on the remaining ones. The next ones are retried after a delay
 * doubling from [FIRST_RETRY_DELAY] up to [MAX_RETRY_DELAY], so that a peer which keeps closing
 * the stream can't make us reopen it in a loop. A stream which stays open longer than
 * [SHORT_LIVED_STREAM] resets the delay. Delayed retries are run via [scheduler].
 *
 * Thread safe.
 */
internal class SingleOutboundStreamPerPeer(
    private val scheduler: (Duration, () -> Unit) -> Unit,
    private val currentTimeMillis: () -> Long,
    private val streamOpener: (Connection, (Stream) -> Unit) -> CompletableFuture<*>
) : ConnectionHandler {

    /**
     * Per peer state, dropped together with the peer's last connection. Attempts started for a
     * dropped [Peer] stop there, so that they never race the ones of the peer reconnecting.
     */
    private class Peer(val id: PeerId) {
        val connections = mutableListOf<Connection>()
        var consecutiveFailures = 0
        var outbound = Outbound.NONE

        /** Identifies the current attempt or the pending retry, the others being stale */
        var attemptId = 0L

        /** The stream of the current attempt once it is ready */
        var stream: Stream? = null

        /** When [stream] was ready */
        var readyAtMillis = 0L

        /** The peer doesn't support the protocol */
        var protocolUnsupported = false

        /**
         * The attempt during which the peer opened a stream of the protocol to us, so that a refusal
         * of that attempt is stale
         */
        var inboundDuringAttemptId = -1L

        /**
         * Where in [connections] a reopen starts looking for an alive connection: right after the
         * one the stream was last opened on, even once that one is removed
         */
        var nextConnectionIndex = 0
    }

    private enum class Outbound {
        NONE,

        /** Opening the stream, until it's ready or fails */
        OPENING,

        /** [Peer.stream] was handed to the router, until the router drops it */
        OPEN,

        /** Waiting for the retry identified by [Peer.attemptId] */
        RETRY_PENDING
    }

    private class Retry(val id: Long, val delay: Duration)

    private val peers = mutableMapOf<PeerId, Peer>()

    override fun handleConnection(conn: Connection) {
        val peerId = conn.remotePeerId
        var peer: Peer
        val attemptId = synchronized(peers) {
            peer = peers.getOrPut(peerId) { Peer(peerId) }
            peer.connections += conn
            if (peer.protocolUnsupported || peer.outbound == Outbound.OPENING || peer.outbound == Outbound.OPEN) {
                null
            } else {
                // Makes a pending retry stale
                peer.outbound = Outbound.OPENING
                peer.nextConnectionIndex = peer.connections.size
                ++peer.attemptId
            }
        }
        conn.closeFuture().thenRun { forgetConnection(peerId, conn) }
        attemptId?.also { openStream(peer, conn, it) }
    }

    /**
     * To be called once the router has dropped an outbound [stream] together with the peer's
     * inbound stream, after both were asked to close.
     *
     * @param preferredConnection the connection to reopen the stream over if still alive, the one
     * which carried the inbound stream
     */
    fun streamDropped(stream: Stream, preferredConnection: Connection?) {
        val peerId = stream.remotePeerId()
        var peer: Peer
        val retry = synchronized(peers) {
            peer = peers[peerId] ?: return
            if (peer.outbound != Outbound.OPEN || peer.stream !== stream) {
                logger.debug("An outbound stream to {} dropped while {}, not reopening it", peerId, peer.outbound)
                return
            }
            val shortLived = currentTimeMillis() - peer.readyAtMillis < SHORT_LIVED_STREAM.toMillis()
            retry(peer, failed = shortLived)
        }
        runRetry(peer, retry, preferredConnection)
    }

    /**
     * To be called once an inbound stream from the peer is negotiated: a peer which didn't support
     * the protocol does now, and gets a stream if it has none, nor any attempt to open one going on
     */
    fun inboundStreamReady(stream: Stream) {
        var peer: Peer
        var conn: Connection
        val attemptId = synchronized(peers) {
            peer = peers[stream.remotePeerId()] ?: return
            peer.protocolUnsupported = false
            if (peer.outbound == Outbound.OPENING) {
                peer.inboundDuringAttemptId = peer.attemptId
            }
            if (peer.outbound != Outbound.NONE) return
            conn = preferredAliveConnection(peer, stream.connection)
                ?: nextAliveConnection(peer)
                ?: return
            peer.outbound = Outbound.OPENING
            ++peer.attemptId
        }
        logger.debug("Opening an outbound stream to {} which opened one to us", peer.id)
        openStream(peer, conn, attemptId)
    }

    /**
     * To be called once the router has rejected our outbound stream [rejected] because the peer
     * already had the outbound stream [kept]. [kept] then stands for ours, so that the router
     * dropping it reopens the stream.
     */
    fun streamRejected(rejected: Stream, kept: Stream) {
        synchronized(peers) {
            val peer = peers[rejected.remotePeerId()] ?: return
            if (peer.outbound != Outbound.OPEN || peer.stream !== rejected) return
            logger.debug("Outbound stream to {} rejected for the one it had already, taking that one", peer.id)
            peer.stream = kept
            // kept predates ours, so it being dropped doesn't count as a short-lived stream
            peer.readyAtMillis = currentTimeMillis() - SHORT_LIVED_STREAM.toMillis()
        }
    }

    private fun forgetConnection(peerId: PeerId, conn: Connection) {
        synchronized(peers) {
            val peer = peers[peerId] ?: return
            val index = peer.connections.indexOf(conn)
            if (index < 0) return
            peer.connections.removeAt(index)
            if (index < peer.nextConnectionIndex) {
                peer.nextConnectionIndex--
            }
            if (peer.connections.isEmpty()) {
                peers -= peerId
            }
        }
    }

    private fun openStream(peer: Peer, conn: Connection, attemptId: Long) {
        // Guarded by the lock
        var readyStream: Stream? = null
        val opening =
            try {
                streamOpener(conn) { stream ->
                    synchronized(peers) {
                        readyStream = stream
                        markReady(peer, attemptId, stream)
                    }
                }
            } catch (e: Exception) {
                CompletableFuture.failedFuture<Unit>(e)
            }
        opening.whenComplete { _, err ->
            if (err != null) {
                // The stream may have been ready and then failed to be handed to the router
                openFailed(peer, attemptId, err) { peer.stream === readyStream }
            } else {
                openFailed(peer, attemptId, IllegalStateException("Stream opened without being ready")) { false }
            }
        }
    }

    /** With the lock held */
    private fun markReady(peer: Peer, attemptId: Long, stream: Stream) {
        if (!isCurrent(peer, Outbound.OPENING, attemptId)) return
        peer.outbound = Outbound.OPEN
        peer.stream = stream
        peer.readyAtMillis = currentTimeMillis()
    }

    /**
     * @param failedOnceReady with the lock held, whether the attempt failed after the stream was
     * ready, while [Outbound.OPEN] rather than [Outbound.OPENING]
     */
    private fun openFailed(peer: Peer, attemptId: Long, err: Throwable, failedOnceReady: () -> Boolean) {
        val retry = synchronized(peers) {
            if (!isCurrent(peer, Outbound.OPENING, attemptId) &&
                !(isCurrent(peer, Outbound.OPEN, attemptId) && failedOnceReady())
            ) {
                return
            }
            if (err.hasCauseOfType(NoSuchRemoteProtocolException::class) && peer.inboundDuringAttemptId != attemptId) {
                logger.debug("{} doesn't support the protocol, not reopening the outbound stream", peer.id)
                peer.outbound = Outbound.NONE
                peer.protocolUnsupported = true
                return
            }
            logger.debug("Couldn't open an outbound stream to {}", peer.id, err)
            retry(peer, failed = true)
        }
        runRetry(peer, retry, null)
    }

    /** With the lock held, once the current attempt is over */
    private fun retry(peer: Peer, failed: Boolean): Retry {
        peer.stream = null
        val delay = if (failed) {
            retryDelay(peer.consecutiveFailures++)
        } else {
            peer.consecutiveFailures = 0
            Duration.ZERO
        }
        peer.outbound = Outbound.RETRY_PENDING
        return Retry(++peer.attemptId, delay)
    }

    private fun runRetry(peer: Peer, retry: Retry, preferredConnection: Connection?) {
        if (retry.delay.isZero) {
            reopenStream(peer, retry.id, preferredConnection)
            return
        }
        logger.debug("Reopening the outbound stream to {} in {}", peer.id, retry.delay)
        try {
            scheduler(retry.delay) { reopenStream(peer, retry.id, preferredConnection) }
        } catch (e: Exception) {
            logger.debug("Couldn't schedule reopening the outbound stream to {}, dropping the retry", peer.id, e)
            synchronized(peers) {
                if (isCurrent(peer, Outbound.RETRY_PENDING, retry.id)) {
                    peer.outbound = Outbound.NONE
                }
            }
        }
    }

    private fun reopenStream(peer: Peer, retryId: Long, preferredConnection: Connection?) {
        var conn: Connection
        val attemptId = synchronized(peers) {
            if (!isCurrent(peer, Outbound.RETRY_PENDING, retryId)) return
            conn = preferredAliveConnection(peer, preferredConnection)
                ?: nextAliveConnection(peer)
                ?: run {
                    // Nothing left to reopen over, a connection added from now on opens the stream
                    peer.outbound = Outbound.NONE
                    return
                }
            peer.outbound = Outbound.OPENING
            ++peer.attemptId
        }
        logger.debug("Reopening the outbound stream to {}", peer.id)
        openStream(peer, conn, attemptId)
    }

    /** With the lock held */
    private fun isCurrent(peer: Peer, outbound: Outbound, attemptId: Long) =
        peers[peer.id] === peer && peer.outbound == outbound && peer.attemptId == attemptId

    /**
     * [preferred] if it's an alive connection of the peer
     */
    private fun preferredAliveConnection(peer: Peer, preferred: Connection?): Connection? {
        val index = peer.connections.indexOf(preferred ?: return null)
        if (index < 0 || preferred.closeFuture().isDone) return null
        peer.nextConnectionIndex = index + 1
        return preferred
    }

    /**
     * The first alive connection of the peer from [Peer.nextConnectionIndex] on, wrapping around
     */
    private fun nextAliveConnection(peer: Peer): Connection? {
        val connections = peer.connections
        val index = connections.indices
            .map { (peer.nextConnectionIndex + it) % connections.size }
            .firstOrNull { !connections[it].closeFuture().isDone }
            ?: return null
        peer.nextConnectionIndex = index + 1
        return connections[index]
    }

    private val Connection.remotePeerId: PeerId get() = secureSession().remoteId

    companion object {
        private val logger = LoggerFactory.getLogger(SingleOutboundStreamPerPeer::class.java)

        val SHORT_LIVED_STREAM: Duration = Duration.ofSeconds(10)
        val FIRST_RETRY_DELAY: Duration = Duration.ofSeconds(1)
        val MAX_RETRY_DELAY: Duration = Duration.ofSeconds(30)

        /**
         * No delay after the first failure, then [FIRST_RETRY_DELAY] doubling up to [MAX_RETRY_DELAY]
         */
        private fun retryDelay(previousFailures: Int): Duration =
            if (previousFailures == 0) {
                Duration.ZERO
            } else {
                val doublings = (previousFailures - 1).coerceAtMost(MAX_DOUBLINGS)
                FIRST_RETRY_DELAY.multipliedBy(1L shl doublings).coerceAtMost(MAX_RETRY_DELAY)
            }

        // Enough for FIRST_RETRY_DELAY to reach MAX_RETRY_DELAY, low enough not to overflow
        private const val MAX_DOUBLINGS = 16
    }
}
