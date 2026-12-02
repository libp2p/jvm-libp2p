package io.libp2p.pubsub.gossip.builders

import io.libp2p.core.PeerId
import io.libp2p.pubsub.gossip.GossipParams
import io.libp2p.pubsub.gossip.defaultDHigh
import io.libp2p.pubsub.gossip.defaultDLazy
import io.libp2p.pubsub.gossip.defaultDLow
import io.libp2p.pubsub.gossip.defaultDOut
import io.libp2p.pubsub.gossip.defaultDScore
import io.libp2p.pubsub.gossip.defaultMaxAcceptedPruneBackoff
import java.time.Duration

class GossipParamsBuilder {
    private var D: Int? = null

    private var DLow: Int? = null

    private var DHigh: Int? = null

    private var DScore: Int? = null

    private var DOut: Int? = null

    private var DLazy: Int? = null

    private var fanoutTTL: Duration? = null

    private var maxGossipMessageSize: Int? = null

    private var gossipSize: Int? = null

    private var gossipHistoryLength: Int? = null

    private var heartbeatInterval: Duration? = null

    private var seenTTL: Duration? = null

    private var maxPeersSentInPruneMsg: Int? = null

    private var maxPeersAcceptedInPruneMsg: Int? = null

    private var pruneBackoff: Duration? = null

    private var backoffSlack: Duration? = null

    private var maxAcceptedPruneBackoff: Duration? = null

    private var gossipFactor: Double? = null

    private var opportunisticGraftPeers: Int? = null

    private var opportunisticGraftTicks: Int? = null

    private var graftFloodThreshold: Duration? = null

    private var maxPublishedMessages: Int? = null

    private var maxTopicsPerPublishedMessage: Int? = null

    private var maxIHaveLength: Int? = null

    private var maxIHaveMessages: Int? = null

    private var iWantFollowupTime: Duration? = null

    private var gossipRetransmission: Int? = null

    private var connectCallback: Function2<PeerId, ByteArray, Unit>? = null

    private var maxIDontWantMessageIds: Int? = null

    private var iDontWantMinMessageSizeThreshold: Int? = null

    private var floodPublishMaxMessageSizeThreshold: Int? = null

    private var iDontWantTTL: Duration? = null

    private var slowPeerPendingBytesThreshold: Int? = null

    private var slowPeerHeartbeatThreshold: Int? = null

    private var maxControlMessageSize: Int? = null

    private var maxIDontWantMessageIdsPerRpc: Int? = null

    private var maxSubscriptionsPerRpc: Int? = null

    private var maxTotalFields: Int? = null

    init {
        val source = GossipParams()
        this.D = source.D
        this.fanoutTTL = source.fanoutTTL
        this.maxGossipMessageSize = source.maxGossipMessageSize
        this.gossipSize = source.gossipSize
        this.gossipHistoryLength = source.gossipHistoryLength
        this.heartbeatInterval = source.heartbeatInterval
        this.seenTTL = source.seenTTL
        this.maxPeersSentInPruneMsg = source.maxPeersSentInPruneMsg
        this.maxPeersAcceptedInPruneMsg = source.maxPeersAcceptedInPruneMsg
        this.pruneBackoff = source.pruneBackoff
        this.floodPublishMaxMessageSizeThreshold = source.floodPublishMaxMessageSizeThreshold
        this.gossipFactor = source.gossipFactor
        this.opportunisticGraftPeers = source.opportunisticGraftPeers
        this.opportunisticGraftTicks = source.opportunisticGraftTicks
        this.graftFloodThreshold = source.graftFloodThreshold
        this.maxPublishedMessages = source.maxPublishedMessages
        this.maxTopicsPerPublishedMessage = source.maxTopicsPerPublishedMessage
        this.maxIHaveLength = source.maxIHaveLength
        this.maxIHaveMessages = source.maxIHaveMessages
        this.iWantFollowupTime = source.iWantFollowupTime
        this.gossipRetransmission = source.gossipRetransmission
        this.connectCallback = source.connectCallback
        this.maxIDontWantMessageIds = source.maxIDontWantMessageIds
        this.iDontWantMinMessageSizeThreshold = source.iDontWantMinMessageSizeThreshold
        this.iDontWantTTL = source.iDontWantTTL
        this.slowPeerPendingBytesThreshold = source.slowPeerPendingBytesThreshold
        this.slowPeerHeartbeatThreshold = source.slowPeerHeartbeatThreshold
        this.maxControlMessageSize = source.maxControlMessageSize
        this.maxIDontWantMessageIdsPerRpc = source.maxIDontWantMessageIdsPerRpc
        this.maxSubscriptionsPerRpc = source.maxSubscriptionsPerRpc
        this.maxTotalFields = source.maxTotalFields
    }

    fun D(value: Int): GossipParamsBuilder = apply { D = value }

    fun DLow(value: Int): GossipParamsBuilder = apply { DLow = value }

    fun DHigh(value: Int): GossipParamsBuilder = apply { DHigh = value }

    fun DScore(value: Int): GossipParamsBuilder = apply { DScore = value }

    fun DOut(value: Int): GossipParamsBuilder = apply { DOut = value }

    fun DLazy(value: Int): GossipParamsBuilder = apply { DLazy = value }

    fun fanoutTTL(value: Duration): GossipParamsBuilder = apply { fanoutTTL = value }

    fun maxGossipMessageSize(value: Int): GossipParamsBuilder = apply { maxGossipMessageSize = value }

    fun gossipSize(value: Int): GossipParamsBuilder = apply { gossipSize = value }

    fun gossipHistoryLength(value: Int): GossipParamsBuilder = apply { gossipHistoryLength = value }

    fun heartbeatInterval(value: Duration): GossipParamsBuilder = apply { heartbeatInterval = value }

    fun seenTTL(value: Duration): GossipParamsBuilder = apply { seenTTL = value }

    fun maxPeersSentInPruneMsg(value: Int): GossipParamsBuilder = apply { maxPeersSentInPruneMsg = value }

    fun maxPeersAcceptedInPruneMsg(value: Int): GossipParamsBuilder = apply { maxPeersAcceptedInPruneMsg = value }

    fun pruneBackoff(value: Duration): GossipParamsBuilder = apply { pruneBackoff = value }

    fun backoffSlack(value: Duration): GossipParamsBuilder = apply { backoffSlack = value }

    fun maxAcceptedPruneBackoff(value: Duration): GossipParamsBuilder =
        apply { maxAcceptedPruneBackoff = value }

    fun gossipFactor(value: Double): GossipParamsBuilder = apply { gossipFactor = value }

    fun opportunisticGraftPeers(value: Int): GossipParamsBuilder = apply {
        opportunisticGraftPeers = value
    }

    fun opportunisticGraftTicks(value: Int): GossipParamsBuilder = apply {
        opportunisticGraftTicks = value
    }

    fun graftFloodThreshold(value: Duration): GossipParamsBuilder = apply {
        graftFloodThreshold = value
    }

    fun maxPublishedMessages(value: Int): GossipParamsBuilder = apply { maxPublishedMessages = value }

    fun maxTopicsPerPublishedMessage(value: Int): GossipParamsBuilder = apply { maxTopicsPerPublishedMessage = value }

    fun maxIHaveLength(value: Int): GossipParamsBuilder = apply { maxIHaveLength = value }

    fun maxIHaveMessages(value: Int): GossipParamsBuilder = apply { maxIHaveMessages = value }

    fun iWantFollowupTime(value: Duration): GossipParamsBuilder = apply { iWantFollowupTime = value }

    fun gossipRetransmission(value: Int): GossipParamsBuilder = apply { gossipRetransmission = value }

    fun connectCallback(value: Function2<PeerId, ByteArray, Unit>): GossipParamsBuilder = apply {
        connectCallback = value
    }

    fun maxIDontWantMessageIds(value: Int): GossipParamsBuilder = apply { maxIDontWantMessageIds = value }

    fun iDontWantMinMessageSizeThreshold(value: Int): GossipParamsBuilder = apply { iDontWantMinMessageSizeThreshold = value }

    fun floodPublishMaxMessageSizeThreshold(value: Int): GossipParamsBuilder = apply { floodPublishMaxMessageSizeThreshold = value }

    fun iDontWantTTL(value: Duration): GossipParamsBuilder = apply { iDontWantTTL = value }

    fun slowPeerPendingBytesThreshold(value: Int): GossipParamsBuilder = apply { slowPeerPendingBytesThreshold = value }

    fun slowPeerHeartbeatThreshold(value: Int): GossipParamsBuilder = apply { slowPeerHeartbeatThreshold = value }

    fun maxControlMessageSize(value: Int): GossipParamsBuilder = apply { maxControlMessageSize = value }

    fun maxTotalFields(value: Int): GossipParamsBuilder = apply { maxTotalFields = value }

    fun maxIDontWantMessageIdsPerRpc(value: Int): GossipParamsBuilder = apply { maxIDontWantMessageIdsPerRpc = value }

    fun maxSubscriptionsPerRpc(value: Int): GossipParamsBuilder = apply { maxSubscriptionsPerRpc = value }

    fun build(): GossipParams {
        calculateMissing()
        checkRequiredFields()
        return GossipParams(
            D = D!!,
            DLow = DLow!!,
            DHigh = DHigh!!,
            DScore = DScore!!,
            DOut = DOut!!,
            DLazy = DLazy!!,
            fanoutTTL = fanoutTTL!!,
            maxGossipMessageSize = maxGossipMessageSize!!,
            gossipSize = gossipSize!!,
            gossipHistoryLength = gossipHistoryLength!!,
            heartbeatInterval = heartbeatInterval!!,
            seenTTL = seenTTL!!,
            floodPublishMaxMessageSizeThreshold = floodPublishMaxMessageSizeThreshold!!,
            gossipFactor = gossipFactor!!,
            opportunisticGraftPeers = opportunisticGraftPeers!!,
            opportunisticGraftTicks = opportunisticGraftTicks!!,
            graftFloodThreshold = graftFloodThreshold!!,
            maxPublishedMessages = maxPublishedMessages,
            maxTopicsPerPublishedMessage = maxTopicsPerPublishedMessage,
            maxIHaveLength = maxIHaveLength!!,
            maxIHaveMessages = maxIHaveMessages!!,
            iWantFollowupTime = iWantFollowupTime!!,
            maxPeersSentInPruneMsg = maxPeersSentInPruneMsg!!,
            maxPeersAcceptedInPruneMsg = maxPeersAcceptedInPruneMsg!!,
            pruneBackoff = pruneBackoff!!,
            gossipRetransmission = gossipRetransmission!!,
            connectCallback = connectCallback!!,
            maxIDontWantMessageIds = maxIDontWantMessageIds!!,
            iDontWantMinMessageSizeThreshold = iDontWantMinMessageSizeThreshold!!,
            iDontWantTTL = iDontWantTTL!!,
            slowPeerPendingBytesThreshold = slowPeerPendingBytesThreshold!!,
            slowPeerHeartbeatThreshold = slowPeerHeartbeatThreshold!!,
            maxControlMessageSize = maxControlMessageSize!!,
            maxIDontWantMessageIdsPerRpc = maxIDontWantMessageIdsPerRpc!!,
            maxSubscriptionsPerRpc = maxSubscriptionsPerRpc!!,
            maxTotalFields = maxTotalFields,
            // defaults to one heartbeat, resolved here so a custom heartbeatInterval is honoured
            backoffSlack = backoffSlack ?: heartbeatInterval!!,
            // defaults to an hour or to pruneBackoff, whichever is longer, resolved here so a
            // pruneBackoff above the hour is honoured rather than rejected by GossipParams
            maxAcceptedPruneBackoff =
            maxAcceptedPruneBackoff ?: defaultMaxAcceptedPruneBackoff(pruneBackoff!!)
        )
    }

    private fun calculateMissing() {
        check(D != null, { "D must not be null" })
        DLow = DLow ?: defaultDLow(D!!)
        DHigh = DHigh ?: defaultDHigh(D!!)
        DScore = DScore ?: defaultDScore(D!!)
        DOut = DOut ?: defaultDOut(D!!, DLow!!)
        DLazy = DLazy ?: defaultDLazy(D!!)
    }

    private fun checkRequiredFields() {
        check(D != null, { "D must not be null" })
        check(DLow != null, { "DLow must not be null" })
        check(DHigh != null, { "DHigh must not be null" })
        check(DScore != null, { "DScore must not be null" })
        check(DOut != null, { "DOut must not be null" })
        check(DLazy != null, { "DLazy must not be null" })
        check(fanoutTTL != null, { "fanoutTTL must not be null" })
        check(maxGossipMessageSize != null, { "maxGossipMessageSize must not be null" })
        check(gossipSize != null, { "gossipSize must not be null" })
        check(gossipHistoryLength != null, { "gossipHistoryLength must not be null" })
        check(heartbeatInterval != null, { "heartbeatInterval must not be null" })
        check(seenTTL != null, { "seenTTL must not be null" })
        check(maxPeersSentInPruneMsg != null, { "maxPeersSentInPruneMsg must not be null" })
        check(pruneBackoff != null, { "pruneBackoff must not be null" })
        check(floodPublishMaxMessageSizeThreshold != null, { "floodPublishMaxMessageSizeThreshold must not be null" })
        check(gossipFactor != null, { "gossipFactor must not be null" })
        check(opportunisticGraftPeers != null, { "opportunisticGraftPeers must not be null" })
        check(opportunisticGraftTicks != null, { "opportunisticGraftTicks must not be null" })
        check(graftFloodThreshold != null, { "graftFloodThreshold must not be null" })
        check(maxIHaveLength != null, { "maxIHaveLength must not be null" })
        check(maxIHaveMessages != null, { "maxIHaveMessages must not be null" })
        check(iWantFollowupTime != null, { "iWantFollowupTime must not be null" })
        check(gossipRetransmission != null, { "gossipRetransmission must not be null" })
        check(connectCallback != null, { "connectCallback must not be null" })
        check(maxIDontWantMessageIds != null, { "maxIDontWantMessageIds must not be null" })
        check(iDontWantMinMessageSizeThreshold != null, { "iDontWantMinMessageSizeThreshold must not be null" })
        check(iDontWantTTL != null, { "iDontWantTTL must not be null" })
        check(slowPeerPendingBytesThreshold != null, { "slowPeerPendingBytesThreshold must not be null" })
        check(slowPeerHeartbeatThreshold != null, { "slowPeerHeartbeatThreshold must not be null" })
        check(maxControlMessageSize != null, { "maxControlMessageSize must not be null" })
        check(maxIDontWantMessageIdsPerRpc != null, { "maxIDontWantMessageIdsPerRpc must not be null" })
        check(maxSubscriptionsPerRpc != null, { "maxSubscriptionsPerRpc must not be null" })
    }
}
