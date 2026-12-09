package io.libp2p.pubsub

import io.libp2p.core.BadPeerException
import io.libp2p.core.ConnectionClosedException
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.pubsub.ValidationResult
import io.libp2p.etc.types.*
import io.libp2p.etc.util.MessageAndPromise
import io.libp2p.etc.util.P2PServiceSemiDuplex
import io.libp2p.etc.util.netty.protobuf.LimitedProtobufVarint32FrameDecoder
import io.netty.channel.ChannelHandler
import io.netty.handler.codec.protobuf.ProtobufDecoder
import io.netty.handler.codec.protobuf.ProtobufEncoder
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender
import org.slf4j.LoggerFactory
import pubsub.pb.Rpc
import java.util.Collections.singletonList
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService

// 1 MB default max message size
const val DEFAULT_MAX_PUBSUB_MESSAGE_SIZE = 1 shl 20

typealias PubsubMessageHandler = (PubsubMessage) -> CompletableFuture<ValidationResult>

open class DefaultPubsubMessage(override val protobufMessage: Rpc.Message) : AbstractPubsubMessage() {
    override val messageId: MessageId = protobufMessage.from.toWBytes() + protobufMessage.seqno.toWBytes()
}

private val logger = LoggerFactory.getLogger(AbstractRouter::class.java)

/**
 * Implements common logic for pubsub routers
 */
abstract class AbstractRouter(
    executor: ScheduledExecutorService,
    override val protocol: PubsubProtocol,
    protected val subscriptionFilter: TopicSubscriptionFilter,
    protected val maxMsgSize: Int,
    override val messageFactory: PubsubMessageFactory,
    protected val seenMessages: SeenCache<Optional<ValidationResult>>,
    protected val messageValidator: PubsubRouterMessageValidator
) : P2PServiceSemiDuplex(executor), PubsubRouter, PubsubRouterDebug {

    protected var msgHandler: PubsubMessageHandler = { throw IllegalStateException("Message handler is not initialized for PubsubRouter") }

    protected open val peersTopics = mutableMultiBiMap<PeerHandler, Topic>()
    protected open val subscribedTopics = linkedSetOf<Topic>()
    protected open val pendingRpcParts = PendingRpcPartsMap<RpcPartsQueue> { DefaultRpcPartsQueue() }

    protected class PendingRpcPartsMap<out TPartsQueue : RpcPartsQueue>(
        private val queueFactory: () -> TPartsQueue
    ) {
        private val map = linkedMapOf<PeerHandler, TPartsQueue>()

        // Peers that received parts since the last flush. Every enqueue goes through
        // [getOrCreateQueue], so this is exactly the set the outbound pump must be notified about:
        // a peer whose queue already held data has been notified before and its pump keeps
        // polling until the queue is empty. This restores the pre-1.3.6 per-flush cost, which was
        // proportional to the peers touched since the last flush, not to all connected peers.
        private val peersWithNewParts = linkedSetOf<PeerHandler>()

        fun getPeersWithPendingOutboundData(): List<PeerHandler> {
            if (peersWithNewParts.isEmpty()) return emptyList()
            val pending = peersWithNewParts.filter { map[it]?.isEmpty() == false }
            peersWithNewParts.clear()
            return pending
        }
        fun getOrCreateQueue(peer: PeerHandler): TPartsQueue {
            peersWithNewParts += peer
            return map.computeIfAbsent(peer) { queueFactory() }
        }
        fun getExistingQueue(peer: PeerHandler) = map[peer]
        fun getQueues(): Map<PeerHandler, TPartsQueue> = map
        fun onDisconnected(peer: PeerHandler) {
            peersWithNewParts -= peer
            map.remove(peer)?.dropAll(ConnectionClosedException())
        }
    }

    override fun publish(msg: PubsubMessage): CompletableFuture<Unit> {
        return submitAsyncOnEventThread {
            if (msg in seenMessages) {
                completedExceptionally(MessageAlreadySeenException("Msg: $msg"))
            } else {
                messageValidator.validate(msg) // check ourselves not to be a bad peer
                seenMessages[msg] = Optional.of(ValidationResult.Valid)
                broadcastOutbound(msg)
            }
        }
    }

    protected open fun submitPublishMessageSilently(toPeer: PeerHandler, msg: PubsubMessage) {
        pendingRpcParts.getOrCreateQueue(toPeer).addPublish(msg.protobufMessage)
    }

    protected open fun submitPublishMessage(toPeer: PeerHandler, msg: PubsubMessage): CompletableFuture<Unit> {
        val sendPromise = CompletableFuture<Unit>()
        pendingRpcParts.getOrCreateQueue(toPeer).addPublish(msg.protobufMessage, sendPromise)
        return sendPromise
    }

    internal open fun validateMessageListLimits(msg: Rpc.RPCOrBuilder): Boolean {
        return true
    }

    /**
     * Per-router caps on repeated-field counts inside inbound RPCs. Enforced before
     * protobuf materialisation by an [RpcCountFrameDecoder] inserted into the stream
     * pipeline. Defaults to [PubsubRpcLimits.NONE] (no pre-decode cap). Subclasses
     * with configured limits (e.g. [io.libp2p.pubsub.gossip.GossipRouter]) override.
     */
    protected open val rpcLimits: PubsubRpcLimits
        get() = PubsubRpcLimits.NONE

    /**
     * Flushes all pending message parts for all peers
     */
    protected fun flushAllPending() {
        pendingRpcParts.getPeersWithPendingOutboundData().forEach {
            notifyOutboundDataAvailable(it)
        }
    }

    override fun addPeer(peer: Stream) = addPeerWithDebugHandler(peer, null)
    override fun addPeerWithDebugHandler(peer: Stream, debugHandler: ChannelHandler?) {
        addNewStreamWithHandler(peer, debugHandler)
    }

    override fun addNewStream(stream: Stream) = addNewStreamWithHandler(stream, null)
    protected fun addNewStreamWithHandler(stream: Stream, handler: ChannelHandler?) {
        initChannelWithHandler(StreamHandler(stream), handler)
    }

    override fun initChannel(streamHandler: StreamHandler) = initChannelWithHandler(streamHandler, null)
    protected open fun initChannelWithHandler(streamHandler: StreamHandler, handler: ChannelHandler?) {
        with(streamHandler.stream) {
            pushHandler(LimitedProtobufVarint32FrameDecoder(maxMsgSize))
            pushHandler(ProtobufVarint32LengthFieldPrepender())
            pushHandler(RpcCountFrameDecoder(rpcLimits))
            pushHandler(ProtobufDecoder(Rpc.RPC.getDefaultInstance()))
            pushHandler(ProtobufEncoder())
            handler?.also { pushHandler(it) }
            pushHandler(streamHandler)
        }
    }

    override fun removePeer(peer: Stream) {
        peer.close()
    }

    /**
     * Broadcasts to peers validated unseen messages received from api
     */
    protected abstract fun broadcastOutbound(msg: PubsubMessage): CompletableFuture<Unit>

    /**
     * Broadcasts to peers validated unseen messages received from another peer
     */
    protected abstract fun broadcastInbound(msgs: List<PubsubMessage>, receivedFrom: PeerHandler)

    /**
     * Processes Pubsub control message
     */
    protected abstract fun processControl(ctrl: Rpc.ControlMessage, receivedFrom: PeerHandler)

    /**
     * Processes Gossipsub extensions messages
     */
    protected abstract fun processExtensions(msg: Rpc.RPC, receivedFrom: PeerHandler)

    override fun onPeerActive(peer: PeerHandler) {
        val partsQueue = pendingRpcParts.getOrCreateQueue(peer)
        subscribedTopics.forEach {
            partsQueue.addSubscribe(it)
        }
        notifyOutboundDataAvailable(peer)
    }

    protected open fun notifyMalformedMessage(peer: PeerHandler) {}
    protected open fun notifyUnseenMessage(peer: PeerHandler, msg: PubsubMessage) {}
    protected open fun notifyNonSubscribedMessage(peer: PeerHandler, msg: Rpc.Message) {}
    protected open fun notifySeenMessage(peer: PeerHandler, msg: PubsubMessage, validationResult: Optional<ValidationResult>) {}

    @Deprecated("Override the overload that also receives the MessageRejectReason")
    protected open fun notifyUnseenInvalidMessage(peer: PeerHandler, msg: PubsubMessage) {}

    /** Defaulted to the deprecated two-argument overload so that existing subclasses keep working. */
    protected open fun notifyUnseenInvalidMessage(
        peer: PeerHandler,
        msg: PubsubMessage,
        reason: MessageRejectReason
    ) {
        @Suppress("DEPRECATION")
        notifyUnseenInvalidMessage(peer, msg)
    }
    protected open fun notifyUnseenValidMessage(peer: PeerHandler, msg: PubsubMessage) {}

    /** Called when the application handler returned [ValidationResult.Ignore] for a first-seen message. */
    protected open fun notifyUnseenIgnoredMessage(peer: PeerHandler, msg: PubsubMessage) {}

    /** Called when this router joins [topic]. Not called again for a topic it has already joined. */
    protected open fun notifySubscribed(topic: Topic) {}

    /** Called when this router leaves [topic]. Not called for a topic it had not joined. */
    protected open fun notifyUnsubscribed(topic: Topic) {}

    protected open fun acceptRequestsFrom(peer: PeerHandler) = true

    /**
     * Called for every inbound RPC before any of it is processed. The control messages it carries
     * (IHAVE/IWANT/GRAFT/PRUNE/IDONTWANT) are not otherwise observable from outside the router.
     */
    protected open fun notifyRpcReceived(peer: PeerHandler, rpc: Rpc.RPC) {}

    /** Called for every outbound RPC, immediately before it is written. */
    protected open fun notifyRpcSent(peer: PeerHandler, rpc: Rpc.RPC) {}

    /** Called for an inbound RPC discarded without being processed. */
    protected open fun notifyRpcDropped(peer: PeerHandler, rpc: Rpc.RPC) {}

    override fun onInboundDropped(peer: PeerHandler, msg: Any) {
        notifyRpcDropped(peer, msg as Rpc.RPC)
    }

    override fun onInbound(peer: PeerHandler, msg: Any) {
        msg as Rpc.RPC

        if (!acceptRequestsFrom(peer)) {
            notifyRpcDropped(peer, msg)
            return
        }

        notifyRpcReceived(peer, msg)

        // Validate message
        if (!validateMessageListLimits(msg)) {
            logger.debug("Dropping msg with lists exceeding limits from peer {}", peer)
            notifyRpcDropped(peer, msg)
            return
        }

        try {
            val subscriptions = msg.subscriptionsList.map { PubsubSubscription(it.topicid, it.subscribe) }
            subscriptionFilter
                .filterIncomingSubscriptions(subscriptions, peersTopics.getByFirst(peer))
                .forEach { handleMessageSubscriptions(peer, it) }
        } catch (e: Exception) {
            logger.debug("Subscription filter error, ignoring message from peer {}", peer, e)
            notifyRpcDropped(peer, msg)
            return
        }

        if (msg.hasControl()) {
            processControl(msg.control, peer)
        }

        if (protocol.supportsExtensions()) {
            processExtensions(msg, peer)
        }

        val (msgSubscribed, nonSubscribed) = msg.publishList
            .partition { rpcMsg -> rpcMsg.topicIDsList.any { it in subscribedTopics } }

        nonSubscribed.forEach { notifyNonSubscribedMessage(peer, it) }

        val pMsgSubscribed = msgSubscribed.map { messageFactory(it) }
        val msgUnseen = pMsgSubscribed
            .filter { subscribedMessage ->
                val seen = seenMessages.getSeen(subscribedMessage)
                if (seen != null) {
                    // Message has been seen
                    notifySeenMessage(peer, seen.message, seen.value)
                    false
                } else {
                    // Message is unseen
                    seenMessages[subscribedMessage] = Optional.empty()
                    notifyUnseenMessage(peer, subscribedMessage)
                    true
                }
            }

        val msgValid = msgUnseen.filter {
            try {
                messageValidator.validate(it)
                true
            } catch (e: Exception) {
                logger.debug("Invalid pubsub message from peer {}: {}", peer, it, e)
                // Avoid rejecting a future legitimate message with the same id
                // (e.g. same from||seqno)
                seenMessages -= it.messageId
                notifyUnseenInvalidMessage(peer, it, MessageRejectReason.ValidationFailed)
                false
            }
        }

        val validFuts = msgValid.map { it to msgHandler(it) }
        val doneUndone = validFuts.groupBy { it.second.isDone }
        val done = doneUndone.getOrDefault(true, emptyList())
        val undone = doneUndone.getOrDefault(false, emptyList())

        validFuts.forEach { (msg, validationFut) ->
            validationFut.thenAcceptAsync(
                { res ->
                    if (res == ValidationResult.Invalid) {
                        // Evict so a later legitimate message with the same id is not
                        // suppressed by this rejected one.
                        seenMessages -= msg.messageId
                        notifyUnseenInvalidMessage(peer, msg, MessageRejectReason.RejectedByHandler)
                    } else {
                        if (res == ValidationResult.Ignore) {
                            notifyUnseenIgnoredMessage(peer, msg)
                        }
                        seenMessages[msg] = Optional.of(res)
                    }
                },
                executor
            )
        }

        // broadcasting in a single chunk those which were validated synchronously
        val validatedMsgs = done.filter {
            try {
                it.second.get() == ValidationResult.Valid
            } catch (e: Exception) {
                logger.warn("Exception while handling message from peer $peer: ${it.first}", e)
                false
            }
        }
            .map { it.first }
        newValidatedMessages(validatedMsgs, peer)
        flushAllPending()

        // broadcast others on completion
        undone.forEach {
            it.second.whenCompleteAsync(
                { res, err ->
                    when {
                        err != null -> logger.warn("Exception while handling message from peer $peer: ${it.first}", err)
                        res == ValidationResult.Invalid -> logger.debug(
                            "Invalid pubsub message from peer {}: {}",
                            peer,
                            it.first
                        )
                        res == ValidationResult.Ignore -> logger.trace(
                            "Ignoring pubsub message from peer {}: {}",
                            peer,
                            it.first
                        )
                        else -> {
                            newValidatedMessages(singletonList(it.first), peer)
                            flushAllPending()
                        }
                    }
                },
                executor
            )
        }
    }

    private fun newValidatedMessages(msgs: List<PubsubMessage>, receivedFrom: PeerHandler) {
        msgs.forEach { notifyUnseenValidMessage(receivedFrom, it) }
        broadcastInbound(msgs, receivedFrom)
    }

    override fun releasePeerState(peer: PeerHandler) {
        peersTopics.removeAllByFirst(peer)
        pendingRpcParts.onDisconnected(peer)
        super.releasePeerState(peer)
    }

    override fun onPeerWireException(peer: PeerHandler?, cause: Throwable) {
        // exception occurred in protobuf decoders
        logger.debug("Malformed message from {} : {}", peer, cause)
        peer?.also { notifyMalformedMessage(it) }
    }

    override fun onServiceException(peer: PeerHandler?, msg: Any?, cause: Throwable) {
        if (cause is BadPeerException) {
            logger.debug("Remote peer ({}) misbehaviour on message {} : {}", peer, msg, cause)
        } else {
            logger.warn("AbstractRouter internal error on message {} from peer {}", msg, peer, cause)
        }
    }

    private fun handleMessageSubscriptions(peer: PeerHandler, msg: PubsubSubscription) {
        if (msg.subscribe) {
            peersTopics.add(peer, msg.topic)
        } else {
            peersTopics.remove(peer, msg.topic)
        }
    }

    protected fun getTopicPeers(topic: Topic) = peersTopics.getBySecond(topic)

    override fun pollOutboundMessage(peer: PeerHandler): MessageAndPromise? {
        val batch = pendingRpcParts.getExistingQueue(peer)?.takeBatch() ?: return null
        notifyRpcSent(peer, batch.rpc)
        return MessageAndPromise(batch.rpc, batch.writePromise)
    }

    override fun subscribe(vararg topics: Topic) {
        runOnEventThread {
            val newTopics = topics.filterNot { it in subscribedTopics }.distinct()
            topics.forEach(::subscribe)
            flushAllPending()
            // Last, so that whatever a filter does here the subscription has already gone out.
            newTopics.forEach(::warnIfNotAcceptedByFilter)
        }
    }

    protected open fun subscribe(topic: Topic) {
        activePeers.forEach { pendingRpcParts.getOrCreateQueue(it).addSubscribe(topic) }
        if (subscribedTopics.add(topic)) notifySubscribed(topic)
    }

    private fun warnIfNotAcceptedByFilter(topic: Topic) {
        val accepted = try {
            subscriptionFilter.canSubscribe(topic)
        } catch (e: Exception) {
            logger.debug("Subscription filter failed to check local topic '{}'", topic, e)
            return
        }
        if (!accepted) {
            logger.warn(
                "Subscribed to topic '{}', which the subscription filter does not accept: " +
                    "remote subscriptions to it are ignored, so no peers will be known for it",
                topic
            )
        }
    }

    override fun unsubscribe(vararg topics: Topic) {
        runOnEventThread {
            topics.forEach(::unsubscribe)
            flushAllPending()
        }
    }

    protected open fun unsubscribe(topic: Topic) {
        activePeers.forEach { pendingRpcParts.getOrCreateQueue(it).addUnsubscribe(topic) }
        if (subscribedTopics.remove(topic)) notifyUnsubscribed(topic)
    }

    override fun getPeerTopics(): CompletableFuture<Map<PeerId, Set<Topic>>> {
        return submitOnEventThread {
            peersTopics.asFirstToSecondMap()
                .map { (key, value) ->
                    key.peerId to value.toSet()
                }
                .toMap()
        }
    }

    protected open fun send(peer: PeerHandler, msg: Rpc.RPC): CompletableFuture<Unit> {
        notifyRpcSent(peer, msg)
        return peer.writeAndFlush(msg)
    }

    override fun initHandler(handler: (PubsubMessage) -> CompletableFuture<ValidationResult>) {
        msgHandler = handler
    }
}
