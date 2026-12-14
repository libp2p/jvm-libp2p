package io.libp2p.pubsub.gossip

import io.libp2p.core.PeerId
import io.libp2p.etc.types.hours
import io.libp2p.etc.types.millis
import io.libp2p.etc.types.minutes
import io.libp2p.etc.types.seconds
import io.libp2p.pubsub.DEFAULT_MAX_PUBSUB_MESSAGE_SIZE
import io.libp2p.pubsub.Topic
import io.libp2p.pubsub.gossip.builders.GossipParamsBuilder
import io.libp2p.pubsub.gossip.builders.GossipPeerScoreParamsBuilder
import io.libp2p.pubsub.gossip.builders.GossipScoreParamsBuilder
import io.libp2p.pubsub.gossip.builders.GossipTopicScoreParamsBuilder
import java.time.Duration
import java.util.Collections
import kotlin.math.max
import kotlin.math.min

typealias Weight = Double

fun defaultDLow(D: Int) = D * 2 / 3
fun defaultDHigh(D: Int) = D * 2
fun defaultDLazy(D: Int) = D
fun defaultDScore(D: Int) = D * 2 / 3
fun defaultDOut(D: Int, DLow: Int) = min(D / 2, max(DLow - 1, 0))
fun defaultMaxAcceptedPruneBackoff(pruneBackoff: Duration): Duration = maxOf(1.hours, pruneBackoff)

// floodPublishMaxMessageSizeThreshold shortcuts
const val NEVER_FLOOD_PUBLISH = 0
const val ALWAYS_FLOOD_PUBLISH = Int.MAX_VALUE

// slowPeerPendingBytesThreshold shortcuts
const val NEVER_DETECT_SLOW_PEER_BY_PENDING_BYTES = Int.MAX_VALUE

/**
 * Default limit for the bytes a single peer may keep queued for outbound delivery.
 *
 * Outbound RPC parts are retained across flushes when they do not fit into a single
 * protocol-limit-valid RPC, so a peer which stops draining accumulates parts - and the message
 * payloads they reference - for as long as the connection stays open. Slow-peer handling is what
 * reclaims that queue, so this limit has to be reachable by a real queue for the retention to be
 * bounded at all.
 *
 * 4 MiB is well above any legitimate steady-state backlog while still bounding total retention to
 * a predictable amount per peer.
 */
const val DEFAULT_SLOW_PEER_PENDING_BYTES_THRESHOLD = 4 * 1024 * 1024

/**
 * Parameters of Gossip 1.1 router
 */
data class GossipParams(
    /**
     * [D] sets the optimal degree for a GossipSub topic mesh. For example, if [D == 6],
     * each peer will want to have about six peers in their mesh for each topic they're subscribed to.
     * [D] should be set somewhere between [DLow] and [DHi].
     */
    val D: Int = 6,

    /**
     * [DLow] sets the lower bound on the number of peers we keep in a GossipSub topic mesh.
     * If we have fewer than [DLow] peers, we will attempt to graft some more into the mesh at
     * the next heartbeat.
     */
    val DLow: Int = defaultDLow(D),

    /**
     * [DHigh] sets the upper bound on the number of peers we keep in a GossipSub topic mesh.
     * If we have more than [DHigh] peers, we will select some to prune from the mesh at the next heartbeat.
     */
    val DHigh: Int = defaultDHigh(D),

    /**
     * [DScore] affects how peers are selected when pruning a mesh due to over subscription.
     * At least [DScore] of the retained peers will be high-scoring, while the remainder are
     * chosen randomly.
     */
    val DScore: Int = defaultDScore(D),

    /**
     * [DOut] sets the quota for the number of outbound connections to maintain in a topic mesh.
     * When the mesh is pruned due to over subscription, we make sure that we have outbound connections
     * to at least [DOut] of the survivor peers. This prevents sybil attackers from overwhelming
     * our mesh with incoming connections.
     *
     * [DOut] must be set below [DLow], and must not exceed [D / 2].
     */
    val DOut: Int = defaultDOut(D, DLow),

    /**
     * [DLazy] affects how many peers we will emit gossip to at each heartbeat.
     * We will send gossip to at least [DLazy] peers outside our mesh. The actual
     * number may be more, depending on GossipSubGossipFactor and how many peers we're
     * connected to.
     */
    val DLazy: Int = defaultDLazy(D),

    /**
     * [fanoutTTL] controls how long we keep track of the fanout state. If it's been
     * [fanoutTTL] since we've published to a topic that we're not subscribed to,
     * we'll delete the fanout map for that topic.
     */
    val fanoutTTL: Duration = 60.seconds,

    /**
     * [maxGossipMessageSize] determines the max acceptable gossip message size. Messages larger than this will
     * be ignored.
     */
    val maxGossipMessageSize: Int = DEFAULT_MAX_PUBSUB_MESSAGE_SIZE,

    /**
     * [gossipSize] controls how many cached message ids we will advertise in
     * IHAVE gossip messages. When asked for our seen message IDs, we will return
     * only those from the most recent [gossipSize] heartbeats. The slack between
     * [gossipSize] and [gossipHistoryLength] allows us to avoid advertising messages
     * that will be expired by the time they're requested.
     *
     * [gossipSize] must be less than or equal to [gossipHistoryLength]
     */
    val gossipSize: Int = 3,

    /**
     * [gossipHistoryLength] controls the size of the message cache used for gossip.
     * The message cache will remember messages for [gossipHistoryLength] heartbeats.
     */
    val gossipHistoryLength: Int = 5,

    /**
     * [heartbeatInterval] controls the time between heartbeats.
     */
    val heartbeatInterval: Duration = 1.seconds,

    /**
     * Expiry time for cache of seen message ids
     */
    val seenTTL: Duration = 2.minutes,

    /**
     * [floodPublishMaxMessageSizeThreshold] controls the maximum size (in bytes) a message will be
     * published using flood publishing mode.
     * When a message size is <= [floodPublishMaxMessageSizeThreshold], published messages are forwarded
     * to all peers with score >= to [GossipScoreParams.publishThreshold]
     *
     * [NEVER_FLOOD_PUBLISH] and [ALWAYS_FLOOD_PUBLISH] can be used as shortcuts.
     *
     * The default is [NEVER_FLOOD_PUBLISH] (0 KiB).
     */
    val floodPublishMaxMessageSizeThreshold: Int = NEVER_FLOOD_PUBLISH,

    /**
     * [gossipFactor] affects how many peers we will emit gossip to at each heartbeat.
     * We will send gossip to [gossipFactor * (total number of non-mesh peers)], or
     * [DLazy], whichever is greater.
     */
    val gossipFactor: Double = 0.25,

    /**
     * [opportunisticGraftPeers] is the number of peers to opportunistically graft.
     */
    val opportunisticGraftPeers: Int = 2,

    /**
     * [opportunisticGraftTicks] is the number of heartbeat ticks for attempting to improve the mesh
     * with opportunistic grafting. Every [opportunisticGraftTicks] we will attempt to select some
     * high-scoring mesh peers to replace lower-scoring ones, if the median score of our mesh peers falls
     * below a threshold (see https://godoc.org/github.com/libp2p/go-libp2p-pubsub#PeerScoreThresholds).
     */
    val opportunisticGraftTicks: Int = 60,

    /**
     * If a GRAFT comes before [graftFloodThreshold] has elapsed since the last PRUNE,
     * then there is an extra score penalty applied to the peer through P7.
     * The window assumes the backoff lasts [pruneBackoff], so a backoff of another length shifts it.
     * Each GRAFT rejected during the backoff makes us PRUNE again, which refreshes the backoff and
     * restarts the window, so a peer that keeps GRAFTing within it keeps getting the extra penalty.
     */
    val graftFloodThreshold: Duration = 10.seconds,

    /**
     * [maxPublishedMessages] is the maximum number of messages allowed in the publish list per
     * gossip message.
     */
    val maxPublishedMessages: Int? = null,

    /**
     * [maxTopicsPerPublishedMessage] is the maximum number of topics a given message can be published to.
     */
    val maxTopicsPerPublishedMessage: Int? = null,

    /**
     * [maxIHaveLength] is the maximum number of messages to include in an IHAVE message.
     * Also controls the maximum number of IHAVE ids we will accept and request with IWANT from a
     * peer within a heartbeat, to protect from IHAVE floods. You should adjust this value from the
     * default if your system is pushing more than 5000 messages in [gossipSize] heartbeats;
     * with the defaults this is 1666 messages/s.
     */
    val maxIHaveLength: Int = 5000,

    /**
     * [maxIHaveMessages] is the maximum number of IHAVE messages to accept from a peer within a heartbeat.
     */
    val maxIHaveMessages: Int = 10,

    /**
     * Time to wait for a message requested through IWANT following an IHAVE advertisement.
     * If the message is not received within this window, a broken promise is declared and
     * the router may apply behavioural penalties.
     */
    val iWantFollowupTime: Duration = 3.seconds,

    /**
     * [maxPeersSentInPruneMsg] controls the number of peers to include in prune Peer eXchange.
     * When we prune a peer that's eligible for PX (has a good score, etc), we will try to
     * send them signed peer records for up to [maxPeersSentInPruneMsg] other peers that we
     * know of.
     */
    val maxPeersSentInPruneMsg: Int = 16,

    /**
     * [maxPeersAcceptedInPruneMsg] is the maximum number of peers we take from the Peer eXchange
     * list of an incoming PRUNE. The PRUNE itself is always processed; any peers beyond this many
     * are discarded before [connectCallback] is invoked. Set to 0 to ignore PX entirely.
     */
    val maxPeersAcceptedInPruneMsg: Int = 16,

    /**
     * [pruneBackoff] controls the backoff time for pruned peers. This is how long
     * a peer must wait before attempting to graft into our mesh again after being pruned.
     * When pruning a peer, we send them our value of [pruneBackoff] so they know
     * the minimum time to wait. Peers running older versions may not send a backoff time,
     * so if we receive a prune message without one, we will wait at least [pruneBackoff]
     * before attempting to re-graft.
     */
    val pruneBackoff: Duration = 1.minutes,

    /**
     * [gossipRetransmission] controls how many times we will allow a peer to request
     * the same message id through IWANT gossip before we start ignoring them. This is designed
     * to prevent peers from spamming us with requests and wasting our resources.
     */
    val gossipRetransmission: Int = 3,

    /**
     * callback to notify outer system to which peers Gossip wants to be connected
     * The second parameter is a signed peer record: https://github.com/libp2p/specs/pull/217
     */
    val connectCallback: (PeerId, ByteArray) -> Unit = { _: PeerId, _: ByteArray -> },

    /**
     * [maxIDontWantMessageIds] is the maximum number of IDONTWANT message ids allowed per heartbeat per peer
     * and must be greater than zero.
     */
    val maxIDontWantMessageIds: Int = maxIHaveLength * maxIHaveMessages,

    /**
     * [iDontWantMinMessageSizeThreshold] controls the minimum size (in bytes) that an incoming message needs to be so that an IDONTWANT message is sent to mesh peers.
     * The default is 16 KiB.
     * To disable sending IDONTWANT messages, set this to a value larger than any permitted message size,
     * such as [Int.MAX_VALUE].
     */
    val iDontWantMinMessageSizeThreshold: Int = 16384,

    /**
     * [iDontWantTTL] Expiry time for cache of received IDONTWANT messages for peers
     */
    val iDontWantTTL: Duration = 3.seconds,

    /**
     * [slowPeerPendingBytesThreshold] controls when a peer's pending outbound queue is considered
     * pressured, and therefore when the queue is eligible to be reclaimed through slow-peer
     * handling. Because retained outbound RPC parts are only ever reclaimed this way, this is the
     * effective bound on how much a single non-draining peer can retain on the heap.
     *
     * Defaults to [DEFAULT_SLOW_PEER_PENDING_BYTES_THRESHOLD]. Set to
     * [NEVER_DETECT_SLOW_PEER_BY_PENDING_BYTES] to disable detection by pending queue size, but
     * note that doing so leaves the pending queue of a peer which never drains unbounded.
     */
    val slowPeerPendingBytesThreshold: Int = DEFAULT_SLOW_PEER_PENDING_BYTES_THRESHOLD,

    /**
     * [slowPeerHeartbeatThreshold] controls how many consecutive heartbeats a peer's pending
     * outbound queue may stay at or above [slowPeerPendingBytesThreshold] before it is processed as
     * slow through `notifySlowPeer`.
     */
    val slowPeerHeartbeatThreshold: Int = 3,

    /**
     * [maxControlMessageSize] bounds the cumulative wire size of a single inbound RPC's control
     * plane - everything except `publish` payloads and `RPC.partial`. Because every protobuf
     * envelope costs at least two wire bytes, this bounds envelope-flooding of every shape with a
     * single counter, enforced before the frame is decoded.
     *
     * The same value bounds the control bytes our own outbound batcher puts into one RPC:
     * `DefaultGossipRpcPartsQueue.takeBatch` splits a batch once this budget is spent, so the
     * library cannot emit a frame its own inbound guard would reject, whatever this is set to.
     * See `ControlBytesBudgetSymmetryTest`.
     */
    val maxControlMessageSize: Int = 256 * 1024,

    /**
     * [maxIDontWantMessageIdsPerRpc] bounds how many IDONTWANT message ids a single outbound RPC
     * may carry. [maxIDontWantMessageIds] remains the per-heartbeat allowance; this splits that
     * allowance across RPCs so each one fits inside [maxControlMessageSize].
     */
    val maxIDontWantMessageIdsPerRpc: Int = 5000,

    /**
     * [maxSubscriptionsPerRpc] bounds how many subscription entries a single outbound RPC may
     * carry. It is an outbound batching limit only: an inbound RPC is bounded by
     * [maxControlMessageSize], and the [io.libp2p.pubsub.TopicSubscriptionFilter] may limit its
     * subscriptions further.
     *
     * It exists because peers do enforce a count here, and typically drop the whole RPC when it is
     * exceeded rather than just the surplus subscriptions - go-libp2p ignores the RPC on any
     * subscription filter error, and [io.libp2p.pubsub.MaxCountTopicSubscriptionFilter] throws.
     * Since a router announces every subscribed topic in one go when a peer becomes active, a node
     * subscribed to many topics would otherwise emit a single unacceptable RPC.
     *
     * Defaults to go-libp2p's limit. Lower it to match the strictest peer you expect to talk to.
     */
    val maxSubscriptionsPerRpc: Int = 500,

    /**
     * [maxTotalFields] bounds how many protobuf fields a single inbound RPC may contain, summed
     * across every nesting level. It backstops [maxControlMessageSize], which bounds allocation
     * only indirectly: the cheapest object protobuf-java will materialise - an empty repeated
     * sub-message such as `subscriptions` or `control.ihave`, or a retained unknown field - costs
     * two wire bytes, so a 256 KiB byte budget alone still admits ~131k allocations from one frame.
     *
     * Read it against [maxControlMessageSize] rather than on its own: the ratio of the two is a
     * minimum average wire size per field, and the limit can only fire below that. At the defaults
     * that is 256 KiB / 65536 = 4 bytes per field, against a floor of 2 for an empty envelope. An
     * RPC whose fields each carry a message id or a topic name is nowhere near it; only one padded
     * with empty or near-empty envelopes is.
     *
     * The 4-byte ratio is chosen to stay clear of shapes a conformant peer can produce. Neither
     * go-libp2p nor rust-libp2p bounds field count - go bounds control bytes only, with a
     * computation equivalent to [maxControlMessageSize] - so the whole burden of not rejecting
     * honest traffic sits here. Short topic names are the tight case: an app using topics of
     * ~16 characters, batching subscriptions or small unsigned publishes, lands near 8 bytes per
     * field and would trip a tighter setting.
     *
     * Enforced on both sides: [io.libp2p.pubsub.RpcMessageCountValidator] rejects an inbound RPC over
     * the limit, and the outbound batcher [io.libp2p.pubsub.gossip.DefaultGossipRpcPartsQueue] splits
     * batches on the same budget (and refuses a single part that exceeds it), so this library never
     * emits a frame its own guard would reject.
     *
     * The default is a loose backstop rather than a tight cap: for real Ethereum shapes, where each
     * field carries a ~22-byte message id or a topic, the [maxControlMessageSize] byte budget binds
     * first, so the field limit mainly catches empty-envelope attacks. A consumer such as Teku may
     * set a lower value to tighten that catch. Null disables the check.
     */
    val maxTotalFields: Int? = 65536,

    /**
     * [backoffSlack] is the extra time we wait after a PRUNE backoff expires before we
     * re-GRAFT the peer. The two sides start their backoff clocks at slightly different moments,
     * so a GRAFT sent right at expiry can still land inside the remote window and be answered with
     * a PRUNE plus a behaviour penalty. rust-libp2p waits one heartbeat by default and
     * go-libp2p-pubsub waits two. It only applies to GRAFTs we send; GRAFTs we receive are
     * checked against the exact backoff. Zero disables the slack. Defaults to one [heartbeatInterval].
     */
    val backoffSlack: Duration = heartbeatInterval,

    /**
     * [maxAcceptedPruneBackoff] caps the backoff we accept from an inbound PRUNE. The value on the
     * wire is a uint64 of seconds chosen by the remote peer, so without a ceiling it reaches
     * [java.time.Duration] arithmetic unchecked: anything above 2^63 arrives as a negative Long,
     * large positive values overflow `Duration.toMillis()`, and the resulting expiry time can
     * overflow too. Honest peers send their own prune backoff here, a minute or so in every
     * implementation, so the ceiling only ever binds on a peer asking for something absurd.
     * rust-libp2p caps it at the same hour.
     *
     * Defaults to an hour, or to [pruneBackoff] where that is longer: a backoff we ask our own
     * peers for is one we must be willing to accept, so a longer [pruneBackoff] raises the
     * ceiling with it rather than being rejected by the check below.
     */
    val maxAcceptedPruneBackoff: Duration = defaultMaxAcceptedPruneBackoff(pruneBackoff)

) {
    init {
        check(!backoffSlack.isNegative, "backoffSlack should be >= 0")
        check(
            maxAcceptedPruneBackoff >= pruneBackoff,
            "maxAcceptedPruneBackoff should be >= pruneBackoff"
        )
        // We convert this to milliseconds on every inbound PRUNE and add the result to the
        // current time, so it has to leave both inside a Long: Duration.toMillis() throws above
        // 2^63 ms, and the expiry would overflow before that. Half of Long.MAX_VALUE leaves room
        // for any epoch-millis clock, and is still several million years past any real setting.
        check(
            maxAcceptedPruneBackoff <= Duration.ofMillis(Long.MAX_VALUE / 2),
            "maxAcceptedPruneBackoff is too large to convert to milliseconds"
        )
        check(D >= 0, "D should be >= 0")
        check(DOut >= 0, "DOut should be >= 0")
        check(DLow >= 0, "DLow should be >= 0")
        check(DHigh >= 0, "DHigh should be >= 0")
        check(DOut < DLow || (DOut == 0 && DLow == 0), "DOut should be < DLow or both 0")
        check(DOut <= D / 2, "DOut should be <= D/2")
        check(DLow <= D, "DLow should be <= D")
        check(DHigh >= D, "DHigh should be >= D")
        check(gossipFactor in 0.0..1.0, "gossipFactor should be in range [0.0, 1.0]")
        check(floodPublishMaxMessageSizeThreshold >= 0, "floodPublishMaxMessageSizeThreshold should be >= 0")
        check(maxIDontWantMessageIds > 0, "maxIDontWantMessageIds should be > 0")
        check(iDontWantMinMessageSizeThreshold >= 0, "iDontWantMinMessageSizeThreshold should be >= 0")
        check(slowPeerPendingBytesThreshold > 0, "slowPeerPendingBytesThreshold should be > 0")
        check(slowPeerHeartbeatThreshold > 0, "slowPeerHeartbeatThreshold should be > 0")
        check(maxControlMessageSize > 0, "maxControlMessageSize should be > 0")
        check(maxIDontWantMessageIdsPerRpc > 0, "maxIDontWantMessageIdsPerRpc should be > 0")
        check(maxSubscriptionsPerRpc > 0, "maxSubscriptionsPerRpc should be > 0")
        check(maxTotalFields == null || maxTotalFields > 0, "maxTotalFields should be > 0 or null")
    }

    companion object {
        @JvmStatic
        fun builder() = GossipParamsBuilder()
    }
}

/**
 * Parameters for Gossip peer scoring
 */
data class GossipScoreParams(

    /**
     * Peer specific params
     */
    val peerScoreParams: GossipPeerScoreParams = GossipPeerScoreParams(),

    /**
     * Topic specific params
     */
    val topicsScoreParams: GossipTopicsScoreParams = GossipTopicsScoreParams(),

    /**
     * [gossipThreshold] is the score threshold below which gossip propagation is supressed;
     * should be negative.
     */
    val gossipThreshold: Double = 0.0,

    /**
     * [publishThreshold] is the score threshold below which we shouldn't publish when using flood
     * publishing (also applies to fanout and floodsub peers); should be negative and <= [gossipThreshold].
     */
    val publishThreshold: Double = 0.0,

    /**
     * [graylistThreshold] is the score threshold below which message processing is supressed altogether,
     * implementing an effective graylist according to peer score; should be negative and < [publishThreshold].
     */
    val graylistThreshold: Double = 0.0,

    /**
     * [acceptPXThreshold] is the score threshold below which PX will be ignored; this should be positive
     * and limited to scores attainable by bootstrappers and other trusted nodes.
     */
    val acceptPXThreshold: Double = 0.0,

    /**
     * [opportunisticGraftThreshold] is the median mesh score threshold before triggering opportunistic
     * grafting; this should have a small positive value.
     */
    val opportunisticGraftThreshold: Double = 0.0
) {
    init {
        check(gossipThreshold <= 0, "gossipThreshold should be <= 0")
        check(publishThreshold <= gossipThreshold, "publishThreshold should be <= than gossipThreshold")
        check(
            graylistThreshold < publishThreshold || (publishThreshold == 0.0 && graylistThreshold == 0.0),
            "graylistThreshold should be < publishThreshold or both 0"
        )
        check(acceptPXThreshold >= 0, "acceptPXThreshold should be >= 0")
        check(opportunisticGraftThreshold >= 0, "opportunisticGraftThreshold should be >= 0")
    }

    companion object {
        @JvmStatic
        fun builder() = GossipScoreParamsBuilder(GossipScoreParams())
    }
}

/**
 * Peer specific params
 */
data class GossipPeerScoreParams(

    /**
     * Aggregate topic score cap; this limits the total contribution of topics towards a positive
     * score. It must be positive (or 0 for no cap).
     */
    val topicScoreCap: Double = 0.0,

    /**
     * Callback supplied by the client code to determine direct peers
     * These peers are connected outside of the mesh, with all (valid)
     * message unconditionally forwarded to them. The client code should maintain open connections
     * to these peers. Note that the peering agreement should be reciprocal with direct peers
     * symmetrically configured at both ends.
     */
    val isDirect: (PeerId) -> Boolean = { false },

    /**
     * P5: Application-specific peer scoring
     */
    val appSpecificScore: (PeerId) -> Double = { 0.0 },

    /**
     * Weight of P₅, the application-specific score.
     * Must be positive, however score values may be negative.
     */
    val appSpecificWeight: Weight = 0.0,

    /**
     * Client callback which indicates if the IP address is whitelisted
     * No colocation penalties are applied to whitelisted IPs
     */
    val ipWhitelisted: (String) -> Boolean = { false },

    /**
     * P6: IP-colocation factor.
     * The parameter has an associated counter which counts the number of peers with the same IP.
     * If the number of peers in the same IP exceeds [ipColocationFactorThreshold], then the value
     * is the square of the difference, ie `(PeersInSameIP - ipColocationFactorThreshold)^2`.
     * If the number of peers in the same IP is less than the threshold, then the value is 0.
     * The weight of the parameter MUST be negative, unless you want to disable for testing.
     * Note: In order to simulate many IPs in a managable manner when testing, you can set the weight to 0
     *       thus disabling the IP colocation penalty.
     */
    val ipColocationFactorWeight: Weight = 0.0,

    /** See [ipColocationFactorWeight] */
    val ipColocationFactorThreshold: Int = 0,

    /**
     * P7: behavioural pattern penalties.
     * This parameter has an associated counter which tracks misbehaviour as detected by the
     * router. The router currently applies penalties for the following behaviors:
     * - attempting to re-graft before the prune backoff time has elapsed.
     * - not following up in IWANT requests for messages advertised with IHAVE.
     * - keeping outbound RPC parts queued above the slow-peer threshold for too many heartbeats.
     *
     * The value of the parameter is the square of the counter over the threshold,
     * which decays with [behaviourPenaltyDecay].
     * The weight of the parameter MUST be negative (or zero to disable).
     */
    val behaviourPenaltyWeight: Weight = 0.0,

    /** See [behaviourPenaltyWeight] */
    val behaviourPenaltyDecay: Double = 0.9,

    /** See [behaviourPenaltyWeight] */
    val behaviourPenaltyThreshold: Double = 1.0,

    /** the decay interval for parameter counters. */
    val decayInterval: Duration = 1.minutes,

    /** counter value below which it is considered 0. */
    val decayToZero: Double = 0.0,

    /** time to remember counters for a disconnected peer. */
    val retainScore: Duration = 10.minutes
) {
    init {
        check(topicScoreCap >= 0.0, "topicScoreCap should be >= 0")
        check(appSpecificWeight >= 0.0, "appSpecificWeight should be >= 0")
        check(ipColocationFactorWeight <= 0.0, "ipColocationFactorWeight should be <= 0")
        check(
            ipColocationFactorWeight == 0.0 || ipColocationFactorThreshold >= 1,
            "ipColocationFactorThreshold should be >= 1"
        )
        check(behaviourPenaltyWeight <= 0.0, "behaviourPenaltyWeight should be <= 0")
        check(
            behaviourPenaltyDecay > 0.0 && behaviourPenaltyDecay <= 1.0,
            "behaviourPenaltyDecay should be in range (0.0, 1.0]"
        )
        check(behaviourPenaltyThreshold >= 0.0, "behaviourPenaltyThreshold should be >= 0")
    }
    companion object {
        @JvmStatic
        fun builder() = GossipPeerScoreParamsBuilder(GossipPeerScoreParams())
    }
}

/**
 * The mapping `topic => GossipTopicScoreParams`
 * If params are not specified for a `topic` explicitly the [defaultParams] is returned
 *
 * Change params only through [setTopicParams] and [clearTopicParams]: they also tell the score caches
 * that params changed. [topicParams] is a read-only view and mutating it throws
 * [UnsupportedOperationException]. It was a mutable map before the caches existed.
 *
 * @see GossipTopicScoreParams
 */
class GossipTopicsScoreParams(
    val defaultParams: GossipTopicScoreParams = GossipTopicScoreParams(),
    topicParamsMap: Map<Topic, GossipTopicScoreParams> = mapOf()
) {
    private val mutableTopicParams: MutableMap<Topic, GossipTopicScoreParams> = topicParamsMap.toMutableMap()

    /**
     * Per-topic params, read-only: mutating this map throws [UnsupportedOperationException], modify
     * params through [setTopicParams] and [clearTopicParams]
     */
    val topicParams: Map<Topic, GossipTopicScoreParams> = Collections.unmodifiableMap(mutableTopicParams)

    /**
     * Incremented on every [clearTopicParams] call and every [setTopicParams] call that changes the
     * params, so score caches can tell that no topic params changed without looking them up
     */
    internal var version: Long = 0
        private set

    operator fun get(topic: Topic) = topicParams.getOrDefault(topic, defaultParams)

    /**
     * Sets the params of [topic]; does nothing when they equal the params already set for it.
     * Neither the map nor [version] is synchronized: call this on the thread
     * that computes scores, as [GossipScore.updateTopicParams] does through the score executor
     */
    fun setTopicParams(topic: Topic, params: GossipTopicScoreParams) {
        // a periodic refresh mostly sets params equal to the current ones: keep those and the caches
        if (mutableTopicParams[topic] == params) return
        mutableTopicParams[topic] = params
        version++
    }

    /** Removes the params of [topic] so that [defaultParams] apply; same threading as [setTopicParams] */
    fun clearTopicParams(topic: Topic) {
        mutableTopicParams.remove(topic)
        version++
    }
}

/**
 * Params for specific topic scoring
 */
data class GossipTopicScoreParams(
    /** The weight of the topic. */
    val topicWeight: Weight = 0.0,

    /**
     * P1: time in the mesh
     * This is the time the peer has been grafted in the mesh.
     * The value of of the parameter is the `time/TimeInMeshQuantum`, capped by [timeInMeshCap]
     * The weight of the parameter MUST be positive (or zero to disable).
     */
    val timeInMeshWeight: Weight = 0.0,
    /** @see timeInMeshWeight */
    val timeInMeshQuantum: Duration = 1.seconds,
    /** @see timeInMeshWeight */
    val timeInMeshCap: Double = 0.0,

    /**
     * P2: first message deliveries
     * This is the number of message deliveries in the topic.
     * The value of the parameter is a counter, decaying with [firstMessageDeliveriesDecay], and capped
     * by [firstMessageDeliveriesCap].
     * The weight of the parameter MUST be positive (or zero to disable).
     */
    val firstMessageDeliveriesWeight: Weight = 0.0,
    /** @see firstMessageDeliveriesWeight */
    val firstMessageDeliveriesDecay: Double = 0.0,
    /** @see firstMessageDeliveriesWeight */
    val firstMessageDeliveriesCap: Double = 0.0,

    /**
     * P3: mesh message deliveries
     * This is the number of message deliveries in the mesh, within the [MeshMessageDeliveriesWindow] of
     * message validation; deliveries during validation also count and are retroactively applied
     * when validation succeeds.
     * This window accounts for the minimum time before a hostile mesh peer trying to game the score
     * could replay back a valid message we just sent them.
     * It effectively tracks first and near-first deliveries, ie a message seen from a mesh peer
     * before we have forwarded it to them.
     * The parameter has an associated counter, decaying with [meshMessageDeliveriesDecay].
     * If the counter exceeds the threshold, its value is 0.
     * If the counter is below the [meshMessageDeliveriesThreshold], the value is the square of
     * the deficit, ie `(messageDeliveriesThreshold - counter)^2`
     * The penalty is only activated after [meshMessageDeliveriesActivation] time in the mesh.
     * The weight of the parameter MUST be negative (or zero to disable).
     */
    val meshMessageDeliveriesWeight: Weight = 0.0, // TODO temporarily exclude this parameter
    /** @see meshMessageDeliveriesWeight */
    val meshMessageDeliveriesDecay: Double = 0.0,
    /** @see meshMessageDeliveriesWeight */
    val meshMessageDeliveriesThreshold: Double = 0.0,
    /** @see meshMessageDeliveriesWeight */
    val meshMessageDeliveriesCap: Double = 0.0,
    /** @see meshMessageDeliveriesWeight */
    val meshMessageDeliveriesActivation: Duration = 1.minutes,
    /** @see meshMessageDeliveriesWeight */
    val meshMessageDeliveryWindow: Duration = 10.millis,

    /**
     * P3b: sticky mesh propagation failures
     * This is a sticky penalty that applies when a peer gets pruned from the mesh with an active
     * mesh message delivery penalty.
     * The weight of the parameter MUST be negative (or zero to disable)
     */
    val meshFailurePenaltyWeight: Weight = 0.0,
    /** @see meshFailurePenaltyWeight */
    val meshFailurePenaltyDecay: Double = 0.0,

    /**
     * P4: invalid messages
     * This is the number of invalid messages in the topic.
     * The value of the parameter is the square of the counter, decaying with
     * [invalidMessageDeliveriesDecay].
     * The weight of the parameter MUST be negative (or zero to disable).
     */
    val invalidMessageDeliveriesWeight: Weight = 0.0,
    /** @see invalidMessageDeliveriesWeight */
    val invalidMessageDeliveriesDecay: Double = 0.0
) {
    init {
        check(timeInMeshWeight >= 0, "timeInMeshWeight should be >= 0")
        check(timeInMeshCap >= 0, "timeInMeshCap should be >= 0")
        check(firstMessageDeliveriesWeight >= 0, "firstMessageDeliveriesWeight should be >= 0")
        check(meshMessageDeliveriesWeight <= 0, "meshMessageDeliveriesWeight should be <= 0")
        check(meshMessageDeliveriesThreshold >= 0, "meshMessageDeliveriesThreshold should be >= 0")
        check(
            meshMessageDeliveriesCap >= meshMessageDeliveriesThreshold,
            "meshMessageDeliveriesCap should be >= meshMessageDeliveriesThreshold"
        )
        check(meshFailurePenaltyWeight <= 0, "meshFailurePenaltyWeight should be <= 0")
        check(invalidMessageDeliveriesWeight <= 0, "invalidMessageDeliveriesWeight should be <= 0")
    }
    companion object {
        @JvmStatic
        fun builder() = GossipTopicScoreParamsBuilder(GossipTopicScoreParams())
    }
}

private fun check(condition: Boolean, errMsg: String) {
    if (!condition) throw IllegalArgumentException(errMsg)
}
