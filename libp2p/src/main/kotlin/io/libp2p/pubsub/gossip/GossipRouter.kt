package io.libp2p.pubsub.gossip

import io.libp2p.core.Connection
import io.libp2p.core.InternalErrorException
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.pubsub.ValidationResult
import io.libp2p.etc.types.*
import io.libp2p.etc.util.P2PService
import io.libp2p.etc.util.runAll
import io.libp2p.pubsub.*
import io.libp2p.pubsub.PubsubRpcLimits
import org.slf4j.LoggerFactory
import pubsub.pb.Rpc
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.collections.Collection
import kotlin.collections.List
import kotlin.collections.MutableMap
import kotlin.collections.MutableSet
import kotlin.collections.any
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.count
import kotlin.collections.drop
import kotlin.collections.filter
import kotlin.collections.filterNot
import kotlin.collections.flatMap
import kotlin.collections.flatten
import kotlin.collections.forEach
import kotlin.collections.getOrPut
import kotlin.collections.isNotEmpty
import kotlin.collections.linkedMapOf
import kotlin.collections.map
import kotlin.collections.mapNotNull
import kotlin.collections.minus
import kotlin.collections.minusAssign
import kotlin.collections.mutableMapOf
import kotlin.collections.mutableSetOf
import kotlin.collections.none
import kotlin.collections.plus
import kotlin.collections.plusAssign
import kotlin.collections.set
import kotlin.collections.shuffled
import kotlin.collections.sortedBy
import kotlin.collections.take
import kotlin.collections.toMutableSet
import kotlin.math.max
import kotlin.math.min

const val MaxBackoffEntries = 10 * 1024
const val MaxBackoffTrimWrites = 32
const val MaxIAskedEntries = 256
const val MaxPeerIHaveEntries = 256
const val MaxIWantRequestsEntries = 10 * 1024
const val MaxPeerIDontWantEntries = 256

typealias CurrentTimeSupplier = () -> Long

fun P2PService.PeerHandler.getRemoteAddress(): Multiaddr = streamHandler.stream.connection.remoteAddress()
fun P2PService.PeerHandler.isOutbound() = streamHandler.stream.connection.isInitiator

fun P2PService.PeerHandler.getPeerProtocol(): PubsubProtocol {
    fun P2PService.StreamHandler.getProtocol(): String? = stream.getProtocol().getNow(null)
    val proto =
        getOutboundHandler()?.getProtocol()
            ?: getInboundHandler()?.getProtocol()
            ?: throw InternalErrorException("Couldn't get peer gossip protocol")
    return PubsubProtocol.fromProtocol(proto)
}

private val logger = LoggerFactory.getLogger(GossipRouter::class.java)

/**
 * Router implementing this protocol: https://github.com/libp2p/specs/tree/master/pubsub/gossipsub
 */
open class GossipRouter(
    val params: GossipParams,
    val scoreParams: GossipScoreParams,
    val currentTimeSupplier: CurrentTimeSupplier,
    val random: Random,
    val name: String,
    val mCache: MCache,
    val score: GossipScore,
    val gossipExtensionsConfig: GossipExtensionsConfig = GossipExtensionsConfig(),

    subscriptionTopicSubscriptionFilter: TopicSubscriptionFilter,
    protocol: PubsubProtocol,
    executor: ScheduledExecutorService,
    messageFactory: PubsubMessageFactory,
    seenMessages: SeenCache<Optional<ValidationResult>>,
    messageValidator: PubsubRouterMessageValidator,
) : AbstractRouter(
    executor,
    protocol,
    subscriptionTopicSubscriptionFilter,
    params.maxGossipMessageSize,
    messageFactory,
    seenMessages,
    messageValidator
) {

    // The idea behind choosing these specific default values for acceptRequestsWhitelist was
    // - from one side are pretty small and safe: peer unlikely be able to drop its score to `graylist`
    //   with 128 messages. But even if so then it's not critical to accept some extra messages before
    //   blocking - not too much space for DoS here
    // - from the other side param values are pretty high to yield good performance gain
    val acceptRequestsWhitelistThresholdScore = 0
    val acceptRequestsWhitelistMaxMessages = 128
    val acceptRequestsWhitelistDuration = 1.seconds

    val fanout: MutableMap<Topic, MutableSet<PeerHandler>> = linkedMapOf()
    val mesh: MutableMap<Topic, MutableSet<PeerHandler>> = linkedMapOf()
    val eventBroadcaster = GossipRouterEventBroadcaster()

    /**
     * Invoked on the event thread once a peer which had an outbound stream has been dropped, after
     * both of its streams have been asked to close, with that outbound stream and the connection
     * which carried the peer's inbound stream if it had one
     */
    internal var outboundStreamDroppedHandler: (Stream, Connection?) -> Unit = { _, _ -> }

    /**
     * Invoked on the event thread once our outbound stream has been rejected, with that stream and
     * the outbound stream the peer already had, which stays in use
     */
    internal var outboundStreamRejectedHandler: (Stream, Stream) -> Unit = { _, _ -> }

    private var outboundStreamsAttached = false

    /**
     * Sets [outboundStreamDroppedHandler] and [outboundStreamRejectedHandler] for the [Gossip] built
     * on this router. Only one can be: a second one would take the handlers over, and the first
     * would silently stop reopening its outbound streams.
     */
    internal fun attachOutboundStreams(dropped: (Stream, Connection?) -> Unit, rejected: (Stream, Stream) -> Unit) {
        check(!outboundStreamsAttached) { "A Gossip is built on this router already, it can't serve another one" }
        outboundStreamsAttached = true
        outboundStreamDroppedHandler = dropped
        outboundStreamRejectedHandler = rejected
    }

    open val heartbeatInitialDelay: Duration = params.heartbeatInterval

    private val lastPublished = linkedMapOf<Topic, Long>()
    private var heartbeatsCount = 0

    // Insertion ordered and trimmed by trimBackOffs on every heartbeat rather than by capacity
    // eviction on insert: see there for what bounds it.
    private val backoffExpireTimes = linkedMapOf<Pair<PeerId, Topic>, Long>()
    private var backOffWritesSinceTrim = 0
    private val iAsked = createLRUMap<PeerHandler, AtomicInteger>(MaxIAskedEntries)
    private val peerIHave = createLRUMap<PeerHandler, AtomicInteger>(MaxPeerIHaveEntries)
    private val iWantRequests = createLRUMap<Pair<PeerHandler, MessageId>, Long>(MaxIWantRequestsEntries)
    private val peerIDontWant = createLRUMap<PeerHandler, IDontWantCacheEntry>(MaxPeerIDontWantEntries)

    // Keep history until recovery or disconnect; capacity eviction prevents sustained pressure detection.
    private val slowPeerQueuePressure = mutableMapOf<PeerHandler, SlowPeerQueuePressure>()
    private val heartbeatTask by lazy {
        executor.scheduleWithFixedDelay(
            ::catchingHeartbeat,
            heartbeatInitialDelay.toMillis(),
            params.heartbeatInterval.toMillis(),
            TimeUnit.MILLISECONDS
        )
    }
    private val acceptRequestsWhitelist = mutableMapOf<PeerHandler, AcceptRequestsWhitelistEntry>()
    override val pendingRpcParts = PendingRpcPartsMap<GossipRpcPartsQueue> { DefaultGossipRpcPartsQueue(params) }

    val gossipExtensionsState = GossipExtensionsState(gossipExtensionsConfig)

    private fun setBackOff(peer: PeerHandler, topic: Topic) = setBackOff(peer, topic, params.pruneBackoff.toMillis())
    private fun setBackOff(peer: PeerHandler, topic: Topic, delay: Long) {
        val key = peer.peerId to topic
        val expireTime = currentTimeSupplier() + delay
        trimBackOffsIfOverBound()
        // A backoff is only ever extended. Otherwise a peer could answer the PRUNE we sent it with
        // a shorter one of its own and talk us into re-GRAFTing before its window is up, which its
        // scorer would charge us for. go-libp2p-pubsub, rust-libp2p and nim-libp2p all take the
        // later of the two instants here.
        val currentExpireTime = backoffExpireTimes[key]
        if (currentExpireTime == null || currentExpireTime < expireTime) {
            backoffExpireTimes[key] = expireTime
        }
    }

    /**
     * Converts the backoff seconds of an inbound PRUNE to the delay we actually apply, capped at
     * [GossipParams.maxAcceptedPruneBackoff]. The wire type is uint64, so a value above 2^63 reaches
     * us as a negative Long: that is a peer asking for an enormous backoff, not a negative one, and
     * it is capped like any other oversized value. Without the cap the conversion itself can
     * overflow, and so can the expiry time we derive from it.
     */
    private fun acceptedBackoffMillis(backoffSeconds: Long): Long {
        val maxMillis = params.maxAcceptedPruneBackoff.toMillis()
        return if (backoffSeconds < 0 || backoffSeconds > maxMillis / 1000) {
            maxMillis
        } else {
            backoffSeconds.seconds.toMillis()
        }
    }

    /**
     * A backoff only ever says something about a peer we are connected to and a topic we hold,
     * because that is the only pair we would GRAFT. Those are bounded by the connection limit and
     * by the topics we joined, both ours to decide. Anything else in [backoffExpireTimes] is kept
     * on the chance that it becomes relevant again - backoff deliberately outlives a disconnect, so
     * that a peer cannot clear its own by reconnecting, and it outlives an unsubscribe, so that
     * re-joining a topic does not re-GRAFT peers we are still in backoff with. That part is what a
     * peer cycling through identities can grow, so that is the part [MaxBackoffEntries] bounds and
     * the part given up first.
     */
    private fun isSpentBackOff(key: Pair<PeerId, Topic>) =
        key.first !in peerIdToPeerHandlerMap || key.second !in mesh

    private fun trimBackOffs() {
        backOffWritesSinceTrim = 0
        // An entry matters until isBackOffWithSlack stops consulting it, which is backoffSlack
        // after it expires. Keeping them beyond that just holds peers and topics we are done with.
        val staleBackOffTime = currentTimeSupplier() - params.backoffSlack.toMillis()
        backoffExpireTimes.entries.removeIf { (_, expireTime) -> expireTime <= staleBackOffTime }

        var excess = backoffExpireTimes.size - MaxBackoffEntries
        if (excess <= 0) return
        backoffExpireTimes.entries.removeIf { (key, _) ->
            (excess > 0 && isSpentBackOff(key)).whenTrue { excess-- }
        }
    }

    /**
     * [trimBackOffs] also runs from the write path once the map is over [MaxBackoffEntries], so
     * that the bound does not depend on the heartbeat having started: that happens on the first
     * outbound stream, and a peer can open an inbound one and write backoffs before then. The
     * counter keeps it to one pass per [MaxBackoffTrimWrites] writes, so a map that is over the
     * bound with nothing to give up does not rescan itself on every write. Between the heartbeats
     * the map can therefore sit that many entries above [MaxBackoffEntries]. Every write counts
     * towards it, not just the ones that add a key: refreshing entries that are already there is
     * how a peer would otherwise hold the map at whatever size it had reached.
     */
    private fun trimBackOffsIfOverBound() {
        if (backoffExpireTimes.size < MaxBackoffEntries) return
        if (++backOffWritesSinceTrim < MaxBackoffTrimWrites) return
        trimBackOffs()
    }

    // Strict check, used for GRAFTs we receive.
    private fun isBackOff(peer: PeerHandler, topic: Topic) =
        currentTimeSupplier() < (backoffExpireTimes[peer.peerId to topic] ?: 0)

    // Check with slack, used before we GRAFT a peer ourselves. The remote clock started its
    // backoff slightly later than ours, so re-GRAFTing exactly at expiry risks a PRUNE + P7 penalty.
    private fun isBackOffWithSlack(peer: PeerHandler, topic: Topic): Boolean {
        val expire = backoffExpireTimes[peer.peerId to topic] ?: return false
        return currentTimeSupplier() < expire + params.backoffSlack.toMillis()
    }

    private fun isBackOffFlood(peer: PeerHandler, topic: Topic): Boolean {
        val expire = backoffExpireTimes[peer.peerId to topic] ?: return false
        // Assumes the backoff lasts pruneBackoff, as in go-libp2p-pubsub: the GRAFT floods while it
        // comes within graftFloodThreshold of the PRUNE. A backoff of another length (e.g. one the
        // peer asked for) shifts that window.
        return currentTimeSupplier() < expire - params.pruneBackoff.toMillis() + params.graftFloodThreshold.toMillis()
    }

    private fun getDirectPeers(topic: Topic): List<PeerHandler> {
        return getTopicPeers(topic).filter(::isDirect)
    }
    private fun isDirect(peer: PeerHandler) = scoreParams.peerScoreParams.isDirect(peer.peerId)
    private fun isConnected(peerId: PeerId) = peers.any { it.peerId == peerId }

    override fun onPeerDisconnected(peer: PeerHandler) {
        // the disconnect is notified even if reopening our outbound stream throws, and the first
        // failure propagates with a later one suppressed in it
        runAll(
            {
                peer.getOutboundHandler()?.also {
                    outboundStreamDroppedHandler(it.stream, peer.getInboundHandler()?.stream?.connection)
                }
            },
            {
                eventBroadcaster.notifyDisconnected(peer.peerId)
                super.onPeerDisconnected(peer)
            }
        )
    }

    override fun outboundStreamRejected(rejected: Stream, kept: Stream) = outboundStreamRejectedHandler(rejected, kept)

    override fun releasePeerIdState(peer: PeerHandler) {
        // Both extension negotiation flags are keyed by peer id, so they are released here rather
        // than in releasePeerState, which runs again when the peer's other stream closes.
        gossipExtensionsState.onPeerDisconnected(peer.peerId)
        super.releasePeerIdState(peer)
    }

    override fun releasePeerState(peer: PeerHandler) {
        mesh.values.forEach { it.remove(peer) }
        fanout.values.forEach { it.remove(peer) }
        acceptRequestsWhitelist -= peer
        slowPeerQueuePressure -= peer
        super.releasePeerState(peer)
    }

    override fun onPeerActive(peer: PeerHandler) {
        super.onPeerActive(peer)
        eventBroadcaster.notifyConnected(peer.peerId, peer.getRemoteAddress())
        heartbeatTask.hashCode() // force lazy initialization
        sendControlExtensions(peer)
    }

    override fun notifyUnseenMessage(peer: PeerHandler, msg: PubsubMessage) {
        iDontWant(msg, peer)
        eventBroadcaster.notifyUnseenMessage(peer.peerId, msg)
        notifyAnyMessage(peer, msg)
    }

    override fun notifySeenMessage(
        peer: PeerHandler,
        msg: PubsubMessage,
        validationResult: Optional<ValidationResult>
    ) {
        eventBroadcaster.notifySeenMessage(peer.peerId, msg, validationResult)
        notifyAnyMessage(peer, msg)
        if (validationResult.isPresent && validationResult.get() != ValidationResult.Invalid) {
            notifyAnyValidMessage(peer, msg)
        }
    }

    override fun notifyUnseenInvalidMessage(
        peer: PeerHandler,
        msg: PubsubMessage,
        reason: MessageRejectReason
    ) {
        eventBroadcaster.notifyUnseenInvalidMessage(peer.peerId, msg, reason)
        super.notifyUnseenInvalidMessage(peer, msg, reason)
    }

    override fun notifyUnseenIgnoredMessage(peer: PeerHandler, msg: PubsubMessage) {
        eventBroadcaster.notifyUnseenIgnoredMessage(peer.peerId, msg)
    }

    override fun notifyNonSubscribedMessage(peer: PeerHandler, msg: Rpc.Message) {
        eventBroadcaster.notifyNonSubscribedMessage(peer.peerId, msg)
    }

    override fun notifySubscribed(topic: Topic) {
        eventBroadcaster.notifySubscribed(topic)
    }

    override fun notifyUnsubscribed(topic: Topic) {
        eventBroadcaster.notifyUnsubscribed(topic)
    }

    override fun notifyRpcReceived(peer: PeerHandler, rpc: Rpc.RPC) {
        eventBroadcaster.notifyRpcReceived(peer.peerId, rpc)
    }

    override fun notifyRpcSent(peer: PeerHandler, rpc: Rpc.RPC) {
        eventBroadcaster.notifyRpcSent(peer.peerId, rpc)
    }

    override fun notifyRpcDropped(peer: PeerHandler, rpc: Rpc.RPC) {
        eventBroadcaster.notifyRpcDropped(peer.peerId, rpc)
    }

    override fun notifyUnseenValidMessage(peer: PeerHandler, msg: PubsubMessage) {
        eventBroadcaster.notifyUnseenValidMessage(peer.peerId, msg)
        notifyAnyValidMessage(peer, msg)
    }

    override fun notifyMalformedMessage(peer: PeerHandler) {
        notifyRouterMisbehavior(peer, 1)
    }

    protected open fun notifyAnyMessage(peer: PeerHandler, msg: PubsubMessage) {
        if (iWantRequests.remove(peer to msg.messageId) != null) {
            notifyIWantComplete(peer, msg)
        }
    }

    protected open fun notifyAnyValidMessage(peer: PeerHandler, msg: PubsubMessage) {
    }

    protected open fun notifyIWantComplete(peer: PeerHandler, msg: PubsubMessage) {
    }

    protected open fun notifyIWantTimeout(peer: PeerHandler, msgId: MessageId) {
        notifyRouterMisbehavior(peer, 1)
    }

    protected open fun notifyMeshed(peer: PeerHandler, topic: Topic) {
        eventBroadcaster.notifyMeshed(peer.peerId, topic)
    }

    fun notifyPruned(peer: PeerHandler, topic: Topic) {
        eventBroadcaster.notifyPruned(peer.peerId, topic)
    }

    fun notifyRouterMisbehavior(peer: PeerHandler, penalty: Int) {
        eventBroadcaster.notifyRouterMisbehavior(peer.peerId, penalty)
    }

    /**
     * Processes a peer whose outbound queue stayed above the slow-peer threshold for the configured
     * number of heartbeats. The default handling first unloads low-priority queued data, then emits
     * the slow-peer event so listeners such as [DefaultGossipScore] can apply their own policy.
     */
    open fun notifySlowPeer(peer: PeerHandler) {
        trimOutboundQueue(peer)
        // will be downscored by GossipScore
        eventBroadcaster.notifySlowPeer(peer.peerId)
    }

    fun trimOutboundQueue(peer: PeerHandler) {
        val partsQueue = pendingRpcParts.getExistingQueue(peer) ?: return
        partsQueue.dropLowPriority()
        if (partsQueue.estimateMaxSerializedSize() >= params.slowPeerPendingBytesThreshold) {
            // last resort is to drop all the queued parts
            partsQueue.dropAll(DroppedRpcPartsException())
        }
    }

    override fun acceptRequestsFrom(peer: PeerHandler): Boolean {
        if (isDirect(peer)) {
            return true
        }

        val curTime = currentTimeSupplier()
        val whitelistEntry = acceptRequestsWhitelist[peer]
        if (whitelistEntry != null &&
            curTime <= whitelistEntry.whitelistedTill &&
            whitelistEntry.messagesAccepted < acceptRequestsWhitelistMaxMessages
        ) {
            acceptRequestsWhitelist[peer] = whitelistEntry.incrementMessageCount()
            return true
        }

        val peerScore = score.score(peer.peerId)
        if (peerScore >= acceptRequestsWhitelistThresholdScore) {
            acceptRequestsWhitelist[peer] =
                AcceptRequestsWhitelistEntry(curTime + acceptRequestsWhitelistDuration.toMillis())
        } else {
            acceptRequestsWhitelist -= peer
        }

        return peerScore >= scoreParams.graylistThreshold
    }

    override val rpcLimits: PubsubRpcLimits by lazy {
        PubsubRpcLimits(
            maxPublishedMessages = params.maxPublishedMessages,
            maxTopicsPerPublishedMessage = params.maxTopicsPerPublishedMessage,
            rejectEmptyPublishEntries = true,
            maxControlMessageSize = params.maxControlMessageSize,
            maxTotalFields = params.maxTotalFields,
        )
    }

    override fun validateMessageListLimits(msg: Rpc.RPCOrBuilder): Boolean {
        return params.maxPublishedMessages?.let { msg.publishCount <= it } ?: true &&
            params.maxTopicsPerPublishedMessage?.let { msg.publishList.none { m -> m.topicIDsCount > it } } ?: true
    }

    private fun processControlMessage(controlMsg: Any, receivedFrom: PeerHandler) {
        when (controlMsg) {
            is Rpc.ControlGraft -> handleGraft(controlMsg, receivedFrom)
            is Rpc.ControlPrune -> handlePrune(controlMsg, receivedFrom)
            is Rpc.ControlIHave -> handleIHave(controlMsg, receivedFrom)
            is Rpc.ControlIWant -> handleIWant(controlMsg, receivedFrom)
            is Rpc.ControlIDontWant -> handleIDontWant(controlMsg, receivedFrom)
        }
    }

    private fun handleGraft(msg: Rpc.ControlGraft, peer: PeerHandler) {
        val topic = msg.topicID
        // ignore GRAFT for unknown topics
        val meshPeers = mesh[topic] ?: return
        when {
            isDirect(peer) ->
                prune(peer, topic)

            isBackOff(peer, topic) -> {
                notifyRouterMisbehavior(peer, 1)
                if (isBackOffFlood(peer, topic)) {
                    notifyRouterMisbehavior(peer, 1)
                }
                prune(peer, topic)
            }

            score.score(peer.peerId) < 0 ->
                prune(peer, topic)

            meshPeers.size >= params.DHigh && !peer.isOutbound() ->
                prune(peer, topic)

            peer !in meshPeers ->
                graft(peer, topic)
        }
    }

    private fun handlePrune(msg: Rpc.ControlPrune, peer: PeerHandler) {
        val topic = msg.topicID
        // we ignore PRUNE for unknown topics, as handleGraft and handleIHave do. We only ever GRAFT
        // on topics we have joined, so a backoff for any other topic is state we would never read,
        // written by whoever asks. go-libp2p-pubsub, rust-libp2p and nim-libp2p all skip it too.
        val meshPeers = mesh[topic] ?: return
        if (meshPeers.remove(peer)) {
            notifyPruned(peer, topic)
        }
        if (this.protocol.supportsBackoffAndPX()) {
            if (msg.hasBackoff()) {
                setBackOff(peer, topic, acceptedBackoffMillis(msg.backoff))
            } else {
                setBackOff(peer, topic)
            }
            if (score.score(peer.peerId) >= scoreParams.acceptPXThreshold) {
                processPrunePeers(msg.peersList)
            }
        } else {
            if (msg.hasBackoff() || msg.peersCount > 0) {
                notifyRouterMisbehavior(peer, 1)
            }
        }
    }

    private fun handleIHave(msg: Rpc.ControlIHave, peer: PeerHandler) {
        // we ignore IHAVE gossip for unknown topics
        if (msg.hasTopicID() && !mesh.containsKey(msg.topicID)) {
            return
        }
        val peerScore = score.score(peer.peerId)
        // we ignore IHAVE gossip from any peer whose score is below the gossip threshold
        if (peerScore < scoreParams.gossipThreshold) return
        if (peerIHave.computeIfAbsent(peer) { AtomicInteger() }.incrementAndGet() > params.maxIHaveMessages) {
            // peer has advertised too many times within this heartbeat interval, ignoring
            return
        }
        val asked = iAsked.computeIfAbsent(peer) { AtomicInteger() }
        if (asked.get() >= params.maxIHaveLength) {
            // peer has already advertised too many messages, ignoring
            return
        }

        val iWant = msg.messageIDsList
            .map { it.toWBytes() }
            .filterNot { seenMessages.isSeen(it) }
        val maxToAsk = min(iWant.size, params.maxIHaveLength - asked.get())
        asked.addAndGet(maxToAsk)
        iWant(peer, iWant.shuffled(random).subList(0, maxToAsk))
    }

    private fun handleIWant(msg: Rpc.ControlIWant, peer: PeerHandler) {
        val peerScore = score.score(peer.peerId)
        if (peerScore < scoreParams.gossipThreshold) return
        msg.messageIDsList
            .map { it.toWBytes() }
            .filterNot { peerDoesNotWantMessage(peer, it) }
            .mapNotNull { mCache.getMessageForPeer(peer.peerId, it) }
            .filter { it.sentCount < params.gossipRetransmission }
            .forEach { submitPublishMessageSilently(peer, it.msg) }
    }

    private fun handleIDontWant(msg: Rpc.ControlIDontWant, peer: PeerHandler) {
        if (!this.protocol.supportsIDontWant()) return
        val peerScore = score.score(peer.peerId)
        if (peerScore < scoreParams.gossipThreshold) return
        val iDontWantCacheEntry = peerIDontWant.computeIfAbsent(peer) { IDontWantCacheEntry() }
        iDontWantCacheEntry.heartbeatMessageIdsCount += msg.messageIDsCount
        if (iDontWantCacheEntry.heartbeatMessageIdsCount > params.maxIDontWantMessageIds) {
            return
        }
        val timeReceived = currentTimeSupplier()
        msg.messageIDsList
            .map { it.toWBytes() }
            .associateWithTo(iDontWantCacheEntry.messageIdsAndTimeReceived) { timeReceived }
    }

    private fun processPrunePeers(peersList: List<Rpc.PeerInfo>) {
        peersList.shuffled(random).take(params.maxPeersAcceptedInPruneMsg)
            .map { PeerId(it.peerID.toByteArray()) to it.signedPeerRecord.toByteArray() }
            .filter { (id, _) -> !isConnected(id) }
            .forEach { (id, record) -> params.connectCallback(id, record) }
    }

    override fun processControl(ctrl: Rpc.ControlMessage, receivedFrom: PeerHandler) {
        ctrl.run {
            (graftList + pruneList + ihaveList + iwantList + idontwantList)
        }.forEach { processControlMessage(it, receivedFrom) }

        if (protocol.supportsExtensions() && ctrl.hasExtensions()) {
            processControlExtensions(ctrl.extensions, receivedFrom)
        }
    }

    private fun processControlExtensions(
        ctrlExtensions: Rpc.ControlExtensions,
        receivedFrom: PeerHandler
    ) {
        logger.trace("Received control extension {}", ctrlExtensions.toString())

        if (gossipExtensionsState.hasReceivedControlExtensionsFrom(receivedFrom.peerId)) {
            logger.trace(
                "Received another control extension message from peer {}",
                receivedFrom.peerId
            )
            notifyRouterMisbehavior(receivedFrom, 10)
            return
        } else {
            gossipExtensionsState.onControlExtensionsMessage(ctrlExtensions, receivedFrom.peerId)
        }
    }

    override fun processExtensions(msg: Rpc.RPC, receivedFrom: PeerHandler) {
        when {
            msg.hasTestExtension() -> {
                if (!gossipExtensionsState.testExtensionsEnabled()) {
                    logger.trace(
                        "Ignoring test extension message from peer {} - test extension disabled",
                        msg
                    )
                    return
                }

                if (!gossipExtensionsState.peerSupportsTestExtensions(receivedFrom.peerId)) {
                    logger.trace(
                        "Ignoring test extension message from peer {} - did peer send ControlExtensions prior?",
                        msg
                    )
                    return
                }

                processTestExtensionMessage(msg.testExtension, receivedFrom)
            }

            msg.hasPartial() -> {
                if (!gossipExtensionsState.partialMessagesEnabled()) {
                    logger.trace(
                        "Ignoring partial messages message from peer {} - partial messages extension disabled",
                        msg
                    )
                    return
                }

                if (!gossipExtensionsState.peerSupportsPartialMessages(receivedFrom.peerId)) {
                    logger.trace(
                        "Ignoring partial messages message from peer {} - did peer send ControlExtensions prior?",
                        msg
                    )
                    return
                }

                processPartialMessageExtension(msg.partial, receivedFrom)
            }
        }
    }

    private fun processTestExtensionMessage(
        testExtensionMessage: Rpc.TestExtension,
        receivedFrom: PeerHandler
    ) {
        logger.trace(
            "Processing test extension message {} from {}",
            testExtensionMessage.toByteArray(),
            receivedFrom.peerId
        )

        val response =
            Rpc.RPC.newBuilder().setTestExtension(Rpc.TestExtension.newBuilder().build()).build()

        send(receivedFrom, response)
    }

    private fun processPartialMessageExtension(
        partialMessagesExtension: Rpc.PartialMessagesExtension,
        receivedFrom: PeerHandler
    ) {
        logger.trace(
            "Processing partial message extension message {} from {}",
            partialMessagesExtension.toString(),
            receivedFrom.peerId
        )
        // TODO: implement partial message handling (https://github.com/libp2p/jvm-libp2p/issues/435)
    }

    override fun broadcastInbound(msgs: List<PubsubMessage>, receivedFrom: PeerHandler) {
        msgs.forEach { pubMsg ->
            val topics = pubMsg.topics
                .asSequence()

            val peersFromMesh = topics
                .mapNotNull { mesh[it] }
                .flatten()

            val peersFromDirectPeers = topics.flatMap { getDirectPeers(it) }

            peersFromDirectPeers
                .plus(peersFromMesh)
                .distinct()
                .minus(receivedFrom)
                .filterNot { peerDoesNotWantMessage(it, pubMsg.messageId) }
                .forEach { submitPublishMessageSilently(it, pubMsg) }
            mCache += pubMsg
        }
        flushAllPending()
    }

    override fun broadcastOutbound(msg: PubsubMessage): CompletableFuture<Unit> {
        msg.topics.forEach { lastPublished[it] = currentTimeSupplier() }

        val floodPublish = msg.size <= params.floodPublishMaxMessageSizeThreshold

        val peers =
            if (floodPublish) {
                selectPeersForOutboundBroadcastingInFloodPublish(msg)
            } else {
                selectPeersForOutboundBroadcasting(msg)
            }

        mCache += msg

        return if (peers.isNotEmpty()) {
            iDontWant(msg)
            val publishedMessages = peers
                .filterNot { peerDoesNotWantMessage(it, msg.messageId) }
                .map { submitPublishMessage(it, msg) }
            flushAllPending()
            if (publishedMessages.isEmpty()) {
                // all peers have sent IDONTWANT for this message id
                CompletableFuture.completedFuture(Unit)
            } else {
                anyComplete(publishedMessages)
            }
        } else {
            completedExceptionally(
                NoPeersForOutboundMessageException("No peers for message topics ${msg.topics} found")
            )
        }
    }

    private fun selectPeersForOutboundBroadcastingInFloodPublish(msg: PubsubMessage): List<PeerHandler> {
        return msg.topics
            .flatMap { getTopicPeers(it) }
            .filter { isDirect(it) || score.score(it.peerId) >= scoreParams.publishThreshold }
    }

    private fun selectPeersForOutboundBroadcasting(msg: PubsubMessage): List<PeerHandler> {
        val fromMesh = msg.topics
            .map { topic ->
                val topicMeshPeers = mesh[topic]
                if (topicMeshPeers != null) {
                    // we are subscribed to the topic
                    if (topicMeshPeers.size < params.D) {
                        // we need extra non-mesh peers for more reliable publishing
                        val nonMeshTopicPeers = getTopicPeers(topic) - topicMeshPeers
                        val (nonMeshTopicPeersAbovePublishThreshold, nonMeshTopicPeersBelowPublishThreshold) =
                            nonMeshTopicPeers.partition { score.score(it.peerId) >= scoreParams.publishThreshold }
                        // this deviates from the original spec but we want at least D peers for publishing
                        // prioritizing mesh peers, then non-mesh peers with acceptable score,
                        // and then underscored non-mesh peers as a last resort
                        listOf(
                            topicMeshPeers,
                            nonMeshTopicPeersAbovePublishThreshold.shuffled(random),
                            nonMeshTopicPeersBelowPublishThreshold.shuffled(random)
                        )
                            .flatten()
                            .take(params.D)
                    } else {
                        topicMeshPeers
                    }
                } else {
                    // we are not subscribed to the topic
                    fanout[topic] ?: getTopicPeers(topic).shuffled(random).take(params.D)
                        .also {
                            if (it.isNotEmpty()) fanout[topic] = it.toMutableSet()
                        }
                }
            }
            .flatten()

        val fromDirectPeers = msg.topics.flatMap { getDirectPeers(it) }

        return fromMesh
            .plus(fromDirectPeers)
            .distinct()
    }

    override fun subscribe(topic: Topic) {
        super.subscribe(topic)
        // Peers that are still within their PRUNE backoff window must be excluded when
        // seeding the mesh on (re-)subscribe; grafting them during backoff is a P7
        // behaviour-penalty violation in go-libp2p-pubsub scorers and matches the JOIN
        // path of the reference implementation. Heartbeat-driven mesh maintenance has
        // always filtered by isBackOff; this path historically did not.
        val fanoutPeers = (fanout[topic] ?: mutableSetOf())
            .filter { score.score(it.peerId) >= 0 && !isDirect(it) && !isBackOffWithSlack(it, topic) }
        val meshPeers = mesh.getOrPut(topic) { mutableSetOf() }
        val otherPeers = (getTopicPeers(topic) - meshPeers - fanoutPeers)
            .filter { score.score(it.peerId) >= 0 && !isDirect(it) && !isBackOffWithSlack(it, topic) }

        if (meshPeers.size < params.D) {
            val addFromFanout = fanoutPeers.shuffled(random)
                .take(params.D - meshPeers.size)
            val addFromOthers = otherPeers.shuffled(random)
                .take(params.D - meshPeers.size - addFromFanout.size)

            (addFromFanout + addFromOthers).forEach {
                graft(it, topic)
            }
            fanout -= topic
            lastPublished -= topic
        }

        activePeers.forEach { sendControlExtensions(it) }
    }

    override fun unsubscribe(topic: Topic) {
        super.unsubscribe(topic)
        mesh[topic]?.copy()?.forEach { prune(it, topic) }
        mesh -= topic
    }

    private fun catchingHeartbeat() {
        try {
            heartbeat()
        } catch (e: Exception) {
            onServiceException(null, null, e)
        }
    }

    private fun heartbeat() {
        heartbeatsCount++
        iAsked.clear()
        peerIHave.clear()
        trackSlowPeers()
        trimBackOffs()

        val staleIWantTime = this.currentTimeSupplier() - params.iWantFollowupTime.toMillis()
        iWantRequests.entries.removeIf { (key, time) ->
            (time < staleIWantTime)
                .whenTrue { notifyIWantTimeout(key.first, key.second) }
        }

        val staleIDontWantTime = this.currentTimeSupplier() - params.iDontWantTTL.toMillis()
        peerIDontWant.entries.removeIf { (_, cacheEntry) ->
            // reset on heartbeat
            cacheEntry.heartbeatMessageIdsCount = 0
            cacheEntry.messageIdsAndTimeReceived.values.removeIf { timeReceived -> timeReceived < staleIDontWantTime }
            // remove entry for peer if no IDONTWANT message ids are left in the cache
            cacheEntry.messageIdsAndTimeReceived.isEmpty()
        }

        try {
            // Heartbeat runs on the router event executor. With the supported single-thread executor,
            // publish/inbound validation tasks cannot mutate mCache while emitGossip consumes this snapshot.
            val gossipMessageIdsByTopic = mCache.getGossipMessageIdsByTopic()

            mesh.entries.forEach { (topic, peers) ->

                // drop underscored peers from mesh
                peers.filter { score.score(it.peerId) < 0 }
                    .forEach { prune(it, topic) }

                if (peers.size < params.DLow) {
                    // need more mesh peers
                    (getTopicPeers(topic) - peers)
                        .filter { score.score(it.peerId) >= 0 && !isDirect(it) && !isBackOffWithSlack(it, topic) }
                        .shuffled(random)
                        .take(params.D - peers.size)
                        .forEach { graft(it, topic) }
                } else if (peers.size > params.DHigh) {
                    // too many mesh peers
                    val sortedPeers = peers
                        .shuffled(random)
                        .sortedBy { score.score(it.peerId) }
                        .asReversed()

                    val bestDPeers = sortedPeers.take(params.DScore)
                    val restPeers = sortedPeers.drop(params.DScore).shuffled(random)
                    val outboundCount = (bestDPeers + restPeers).take(params.D).count { it.isOutbound() }
                    val outPeers = restPeers
                        .filter { it.isOutbound() }
                        .take(max(0, params.DOut - outboundCount))

                    val toDropPeers = (outPeers + bestDPeers + restPeers).drop(params.D)
                    toDropPeers.forEach { prune(it, topic) }
                }

                // keep outbound peers > DOut
                val outboundCount = peers.count { it.isOutbound() }
                (getTopicPeers(topic) - peers)
                    .filter { it.isOutbound() && score.score(it.peerId) >= 0 && !isDirect(it) && !isBackOffWithSlack(it, topic) }
                    .shuffled(random)
                    .take(max(0, params.DOut - outboundCount))
                    .forEach { graft(it, topic) }

                // opportunistic grafting
                if (heartbeatsCount % params.opportunisticGraftTicks == 0 && peers.size > 1) {
                    val scoreMedian = peers.map { score.score(it.peerId) }.median()
                    if (scoreMedian < scoreParams.opportunisticGraftThreshold) {
                        (getTopicPeers(topic) - peers)
                            .filter { score.score(it.peerId) > scoreMedian && !isDirect(it) && !isBackOffWithSlack(it, topic) }
                            .take(params.opportunisticGraftPeers)
                            .forEach { graft(it, topic) }
                    }
                }

                emitGossip(topic, peers, gossipMessageIdsByTopic)
            }
            fanout.entries.forEach { (topic, peers) ->
                peers.removeIf {
                    it !in getTopicPeers(topic) || score.score(it.peerId) < scoreParams.publishThreshold
                }
                val needMore = params.D - peers.size
                if (needMore > 0) {
                    peers += (getTopicPeers(topic) - peers)
                        .filter { score.score(it.peerId) >= scoreParams.publishThreshold && !isDirect(it) }
                        .shuffled(random)
                        .take(needMore)
                }
                emitGossip(topic, peers, gossipMessageIdsByTopic)
            }
            lastPublished.entries.removeIf { (topic, lastPub) ->
                (currentTimeSupplier() - lastPub > params.fanoutTTL.toMillis())
                    .whenTrue { fanout.remove(topic) }
            }

            mCache.shift()

            flushAllPending()
        } catch (t: Exception) {
            logger.warn("Exception in gossipsub heartbeat", t)
        }
    }

    private fun trackSlowPeers() {
        pendingRpcParts.getQueues().forEach { (peer, queue) ->
            if (queue.estimateMaxSerializedSize() >= params.slowPeerPendingBytesThreshold) {
                val pressure = slowPeerQueuePressure.getOrPut(peer) { SlowPeerQueuePressure() }
                pressure.heartbeatsAboveThreshold++
                if (pressure.heartbeatsAboveThreshold >= params.slowPeerHeartbeatThreshold) {
                    notifySlowPeer(peer)
                    pressure.heartbeatsAboveThreshold = 0
                }
            } else {
                slowPeerQueuePressure -= peer
            }
        }
    }

    private fun emitGossip(
        topic: Topic,
        excludePeers: Collection<PeerHandler>,
        gossipMessageIdsByTopic: Map<Topic, Set<MessageId>>
    ) {
        val ids = gossipMessageIdsByTopic[topic] ?: return

        val shuffledMessageIds = ids.shuffled(random).take(params.maxIHaveLength)
        val peers = (getTopicPeers(topic) - excludePeers)
            .filter { score.score(it.peerId) >= scoreParams.gossipThreshold && !isDirect(it) }

        peers.shuffled(random)
            .take(max((params.gossipFactor * peers.size).toInt(), params.DLazy))
            .forEach { enqueueIhave(it, shuffledMessageIds, topic) }
    }

    private fun graft(peer: PeerHandler, topic: Topic) {
        mesh.getOrPut(topic) { mutableSetOf() }.add(peer)
        enqueueGraft(peer, topic)
        notifyMeshed(peer, topic)
    }

    private fun prune(peer: PeerHandler, topic: Topic) {
        setBackOff(peer, topic)
        enqueuePrune(peer, topic)
        if (mesh[topic]?.remove(peer) == true) {
            notifyPruned(peer, topic)
        }
    }

    private fun peerDoesNotWantMessage(peer: PeerHandler, messageId: MessageId): Boolean {
        return peerIDontWant[peer]?.messageIdsAndTimeReceived?.contains(messageId) == true
    }

    private fun iWant(peer: PeerHandler, messageIds: List<MessageId>) {
        if (messageIds.isEmpty()) return
        messageIds[random.nextInt(messageIds.size)]
            .also { iWantRequests[peer to it] = currentTimeSupplier() }
        enqueueIwant(peer, messageIds)
    }

    private fun iDontWant(msg: PubsubMessage, receivedFrom: PeerHandler? = null) {
        if (!this.protocol.supportsIDontWant()) return
        if (msg.size < params.iDontWantMinMessageSizeThreshold) return
        // we need to send IDONTWANT messages to mesh peers immediately in order for them to have an effect
        msg.topics
            .mapNotNull { mesh[it] }
            .flatten()
            .distinct()
            .minus(setOfNotNull(receivedFrom))
            .forEach { enqueueIDontWant(it, msg.messageId) }
    }

    private fun enqueuePrune(peer: PeerHandler, topic: Topic) {
        val peerQueue = pendingRpcParts.getOrCreateQueue(peer)
        if (peer.getPeerProtocol().supportsBackoffAndPX() && this.protocol.supportsBackoffAndPX()) {
            val backoffPeers = (getTopicPeers(topic) - peer)
                .take(params.maxPeersSentInPruneMsg)
                .filter { score.score(it.peerId) >= 0 }
                .map { it.peerId }
            peerQueue.addPrune(topic, params.pruneBackoff.seconds, backoffPeers)
        } else {
            peerQueue.addPrune(topic)
        }
    }

    private fun enqueueGraft(peer: PeerHandler, topic: Topic) =
        pendingRpcParts.getOrCreateQueue(peer).addGraft(topic)

    private fun enqueueIwant(peer: PeerHandler, messageIds: List<MessageId>) =
        pendingRpcParts.getOrCreateQueue(peer).addIWants(messageIds)

    private fun enqueueIhave(peer: PeerHandler, messageIds: List<MessageId>, topic: Topic) =
        pendingRpcParts.getOrCreateQueue(peer).addIHaves(messageIds, topic)

    private fun enqueueIDontWant(peer: PeerHandler, messageId: MessageId) {
        if (!peer.getPeerProtocol().supportsIDontWant()) {
            return
        }
        pendingRpcParts.getOrCreateQueue(peer).addIDontWant(messageId)
    }

    private fun sendControlExtensions(peer: PeerHandler) {
        if (!this.protocol.supportsExtensions()) {
            logger.trace(
                "Protocol does not support extensions. Won't send control extensions message."
            )
            return
        }

        if (gossipExtensionsState.hasSentControlExtensionsTo(peer.peerId)) {
            logger.trace(
                "Already sent control extensions msg to peer {}. Won't send another one.",
                peer.peerId
            )
            return
        }

        logger.trace("Sending control extensions message to peer {}", peer.peerId)

        pendingRpcParts.getOrCreateQueue(peer)
            .addControlExtensions(gossipExtensionsState.localExtensionSupport)
        gossipExtensionsState.registerControlExtensionMessageSentToPeers(peer.peerId)
    }

    data class AcceptRequestsWhitelistEntry(val whitelistedTill: Long, val messagesAccepted: Int = 0) {
        fun incrementMessageCount() = AcceptRequestsWhitelistEntry(whitelistedTill, messagesAccepted + 1)
    }

    data class IDontWantCacheEntry(
        var heartbeatMessageIdsCount: Int = 0,
        val messageIdsAndTimeReceived: MutableMap<MessageId, Long> = mutableMapOf()
    )

    private data class SlowPeerQueuePressure(
        var heartbeatsAboveThreshold: Int = 0
    )
}
