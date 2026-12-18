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
    // doesn't speak gossip. A binding of its own tells the stream of this attempt apart from any
    // other gossip stream to the peer. The router's clock is read on each use rather than here,
    // so a router mocked without one still builds.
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
            onReady(ch as Stream)
            return try {
                this@Gossip.initChannel(ch, selectedProtocol)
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

    override fun initChannel(ch: P2PChannel, selectedProtocol: String): CompletableFuture<out Unit> {
        logger.trace("Gossip initChannel - selected protocol: {}", selectedProtocol)
        val stream = ch as Stream
        router.addPeerWithDebugHandler(stream, debugGossipHandler)
        if (!stream.isInitiator) {
            outboundStreams.inboundStreamReady(stream)
        }
        return CompletableFuture.completedFuture(Unit)
    }
}
