package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import org.slf4j.LoggerFactory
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
 * [handleConnection] opens a stream when this is the first connection to the peer. [reopenStream]
 * opens a new one over a connection to the peer which is still alive, and is meant to be called
 * once the router has dropped the peer, be it because the connection carrying the stream was
 * closed or because either side reset one of the peer's streams.
 *
 * Reopening only after the router has dropped the peer, rather than as soon as the stream closes,
 * matters: dropping the peer closes its inbound stream too, and the remote reopens its outbound
 * stream as a result. If our new stream reached the remote before that close, the remote would pair
 * it with its doomed outbound stream and close it along with it, and both sides would keep
 * reopening and closing each other's new streams. That's also why the new stream should go over
 * the connection which carried the closed inbound stream, when it is still alive: frames of one
 * connection arrive in order, those of different connections don't.
 *
 * Only one stream is opened at a time per peer: an attempt ends when [streamReady] is called for it
 * or when the [streamOpener] future fails. A stream failing to open is reopened over another
 * connection only if its own connection was closed meanwhile, so that a peer not supporting the
 * protocol doesn't make us reopen it over and over.
 *
 * Thread safe.
 */
class SingleOutboundStreamPerPeer(
    private val streamOpener: (Connection) -> CompletableFuture<*>
) : ConnectionHandler {

    private val connectionsByPeer = mutableMapOf<PeerId, MutableList<Connection>>()
    private val openingPeers = mutableSetOf<PeerId>()

    override fun handleConnection(conn: Connection) {
        val peerId = conn.remotePeerId
        val isFirstConnection = synchronized(connectionsByPeer) {
            val connections = connectionsByPeer.getOrPut(peerId) { mutableListOf() }
            connections += conn
            connections.size == 1
        }
        conn.closeFuture().thenRun { forgetConnection(peerId, conn) }
        if (isFirstConnection) {
            openStream(conn)
        }
    }

    private fun forgetConnection(peerId: PeerId, conn: Connection) {
        synchronized(connectionsByPeer) {
            val connections = connectionsByPeer[peerId] ?: return
            connections -= conn
            if (connections.isEmpty()) {
                connectionsByPeer -= peerId
            }
        }
    }

    /**
     * @param preferredConnection the connection to open the stream over, if still alive
     */
    fun reopenStream(peerId: PeerId, preferredConnection: Connection? = null) {
        val conn = preferredConnection?.takeUnless { it.closeFuture().isDone }
            ?: aliveConnection(peerId)
            ?: return
        logger.debug("Reopening the outbound stream to {}", peerId)
        openStream(conn)
    }

    private fun aliveConnection(peerId: PeerId): Connection? =
        synchronized(connectionsByPeer) {
            connectionsByPeer[peerId]?.firstOrNull { !it.closeFuture().isDone }
        }

    private fun openStream(conn: Connection) {
        val peerId = conn.remotePeerId
        val alreadyOpening = synchronized(connectionsByPeer) { !openingPeers.add(peerId) }
        if (alreadyOpening) {
            logger.debug("An outbound stream to {} is being opened already", peerId)
            return
        }
        val opening = try {
            streamOpener(conn)
        } catch (e: Exception) {
            CompletableFuture.failedFuture<Unit>(e)
        }
        opening.whenComplete { _, err ->
            if (err != null) {
                synchronized(connectionsByPeer) { openingPeers -= peerId }
                if (conn.closeFuture().isDone) {
                    reopenStream(peerId)
                } else {
                    logger.debug("Couldn't open an outbound stream to {}", peerId, err)
                }
            }
        }
    }

    /**
     * To be called once a stream opened by [streamOpener] is ready, before the router gets to see
     * it: the router may drop the peer as soon as it does, and the reopen that follows mustn't be
     * taken for a duplicate of this attempt
     */
    fun streamReady(peerId: PeerId) {
        synchronized(connectionsByPeer) { openingPeers -= peerId }
    }

    private val Connection.remotePeerId: PeerId get() = secureSession().remoteId

    companion object {
        private val logger = LoggerFactory.getLogger(SingleOutboundStreamPerPeer::class.java)
    }
}
