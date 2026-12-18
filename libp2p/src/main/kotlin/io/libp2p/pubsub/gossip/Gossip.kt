package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.P2PChannel
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolDescriptor
import io.libp2p.core.pubsub.PubsubApi
import io.libp2p.pubsub.PubsubApiImpl
import io.libp2p.pubsub.PubsubProtocol
import io.libp2p.pubsub.gossip.builders.GossipRouterBuilder
import io.netty.channel.ChannelHandler
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture

class Gossip @JvmOverloads constructor(
    private val router: GossipRouter = GossipRouterBuilder().build(),
    private val api: PubsubApi = PubsubApiImpl(router),
    private val debugGossipHandler: ChannelHandler? = null
) :
    ProtocolBinding<Unit>, ConnectionHandler, PubsubApi by api {

    private val logger = LoggerFactory.getLogger(Gossip::class.java)

    // A failed negotiation fails the controller, with NoSuchRemoteProtocolException if the peer
    // doesn't speak gossip. The binding of its own is the only way an outbound stream reaches the
    // router, see initChannel. The router's clock is read on each use rather than here, so a
    // router mocked without one still builds.
    private val outboundStreams = SingleOutboundStreamPerPeer(
        router::scheduleOnEventThread,
        { router.currentTimeSupplier() }
    ) { conn, onReady ->
        conn.muxerSession().createStream(listOf(OutboundStreamBinding(onReady))).controller
    }

    private inner class OutboundStreamBinding(private val onReady: (Stream) -> Unit) : ProtocolBinding<Unit> {
        override val protocolDescriptor get() = this@Gossip.protocolDescriptor

        override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
            // Ready before the router sees the stream, as it may drop it right away. Failing to hand
            // it over then ends the attempt as a drop of the stream.
            logger.trace("Gossip outbound stream - selected protocol: {}", selectedProtocol)
            onReady(ch as Stream)
            return try {
                router.addPeerWithDebugHandler(ch, debugGossipHandler)
                CompletableFuture.completedFuture(Unit)
            } catch (e: Throwable) {
                // Any failure, Errors included, as the attempt is over and nothing else reopens it
                ch.close()
                outboundStreams.streamDropped(ch, null)
                CompletableFuture.failedFuture(e)
            }
        }
    }

    fun updateTopicScoreParams(scoreParams: Map<String, GossipTopicScoreParams>) {
        router.score.updateTopicParams(scoreParams)
    }

    fun getGossipScore(peerId: PeerId): Double {
        return router.score.getCachedScore(peerId)
    }

    override val protocolDescriptor =
        when (router.protocol) {
            PubsubProtocol.Gossip_V_1_3 -> {
                ProtocolDescriptor(
                    PubsubProtocol.Gossip_V_1_3.announceStr,
                    PubsubProtocol.Gossip_V_1_2.announceStr,
                    PubsubProtocol.Gossip_V_1_1.announceStr,
                    PubsubProtocol.Gossip_V_1_0.announceStr
                )
            }
            PubsubProtocol.Gossip_V_1_2 -> {
                ProtocolDescriptor(
                    PubsubProtocol.Gossip_V_1_2.announceStr,
                    PubsubProtocol.Gossip_V_1_1.announceStr,
                    PubsubProtocol.Gossip_V_1_0.announceStr
                )
            }
            PubsubProtocol.Gossip_V_1_1 -> {
                ProtocolDescriptor(
                    PubsubProtocol.Gossip_V_1_1.announceStr,
                    PubsubProtocol.Gossip_V_1_0.announceStr
                )
            }
            else -> {
                ProtocolDescriptor(PubsubProtocol.Gossip_V_1_0.announceStr)
            }
        }

    // Last, after every property initializer: a Gossip that fails to build must not hold the router
    init {
        router.attachOutboundStreams(outboundStreams)
    }

    override fun handleConnection(conn: Connection) = outboundStreams.handleConnection(conn)

    /**
     * Hands a gossip stream the peer opened to us to the router. One we opened, through
     * [io.libp2p.core.Host.newStream] or [dial], is refused and closed: Gossip opens its outbound
     * stream to each peer from [handleConnection] by itself, and the router keeps a single one per
     * peer, so another one would get ours rejected, or be rejected itself. That requires Gossip to
     * be registered as a [ConnectionHandler] too, which adding it to the host builder's protocols
     * does, and [io.libp2p.core.Host.addProtocolHandler] doesn't. Only streams added to the router
     * directly, through [GossipRouter.addPeer], bypass this.
     *
     * The refusal comes after the protocol was negotiated, so the remote's router may have taken
     * the refused stream as our inbound one already. Closing it then drops us there once, and the
     * peering is rebuilt as after any other drop.
     */
    override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
        logger.trace("Gossip initChannel - selected protocol: {}", selectedProtocol)
        val stream = ch as Stream
        if (stream.isInitiator) {
            stream.close()
            return CompletableFuture.failedFuture(
                UnsupportedOperationException(
                    "Gossip opens its outbound streams itself when registered as a connection handler, " +
                        "don't open one by hand"
                )
            )
        }
        router.addPeerWithDebugHandler(stream, debugGossipHandler)
        outboundStreams.inboundStreamReady(stream)
        return CompletableFuture.completedFuture(Unit)
    }
}
