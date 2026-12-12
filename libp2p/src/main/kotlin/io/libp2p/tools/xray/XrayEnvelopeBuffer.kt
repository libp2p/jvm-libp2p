package io.libp2p.tools.xray

import io.libp2p.tools.xray.pb.XrayProto.Envelope
import java.util.ArrayDeque

/**
 * The probe's only envelope storage, bounded by [maxBytes] of approximate heap usage.
 *
 * Envelopes the sink has not written yet are `unsent`. Envelopes it has written are kept as `sent`
 * while there is room, so that after a reconnect the range the backend missed can be replayed
 * (the Go probe's ring buffer). Room for new envelopes is made by evicting the oldest sent ones;
 * when the unsent ones alone fill the buffer, [add] fails and the caller has to resync.
 *
 * Seqs are contiguous: [floorSeq] is the lowest seq such that every envelope from it on is retained.
 *
 * NOT thread safe: guarded by the probe lock.
 */
internal class XrayEnvelopeBuffer(private val maxBytes: Long) {
    private val sent = ArrayDeque<Envelope>()
    private val unsent = ArrayDeque<Envelope>()

    var bytes = 0L
        private set

    var floorSeq = 1L
        private set

    val hasUnsent get() = unsent.isNotEmpty()

    val unsentCount get() = unsent.size

    /** Makes room for [cost] bytes by evicting sent envelopes; false if the unsent ones alone are too many. */
    fun makeRoom(cost: Long): Boolean {
        while (bytes + cost > maxBytes && sent.isNotEmpty()) {
            val evicted = sent.removeFirst()
            bytes -= cost(evicted)
            floorSeq = evicted.seq + 1
        }
        return bytes + cost <= maxBytes
    }

    fun add(env: Envelope): Boolean {
        val cost = cost(env)
        if (!makeRoom(cost)) return false
        unsent.addLast(env)
        bytes += cost
        return true
    }

    /** Hands out unsent envelopes, up to about [maxBatchBytes], and keeps them as sent. */
    fun takeUnsent(maxBatchBytes: Long): List<Envelope> {
        val batch = mutableListOf<Envelope>()
        var batchBytes = 0L
        while (unsent.isNotEmpty() && (batch.isEmpty() || batchBytes < maxBatchBytes)) {
            val env = unsent.removeFirst()
            batchBytes += cost(env)
            batch += env
            sent.addLast(env)
        }
        return batch
    }

    /**
     * Prepares a replay from [fromSeq]: sent envelopes before it are dropped (the backend has them),
     * the rest become unsent again. Returns false, changing nothing, if [fromSeq] is not covered.
     */
    fun rewind(fromSeq: Long, nextSeq: Long): Boolean {
        if (fromSeq < floorSeq || fromSeq > nextSeq) return false
        while (sent.isNotEmpty() && sent.peekFirst().seq < fromSeq) {
            bytes -= cost(sent.removeFirst())
        }
        floorSeq = fromSeq
        while (sent.isNotEmpty()) unsent.addFirst(sent.removeLast())
        return true
    }

    /** Drops everything; only envelopes from [nextSeq] on can be replayed afterwards. */
    fun clear(nextSeq: Long) {
        sent.clear()
        unsent.clear()
        bytes = 0
        floorSeq = nextSeq
    }

    companion object {
        /** Rough per-envelope heap overhead on top of the serialized size: the message objects and the deque slot. */
        const val ENVELOPE_OVERHEAD = 200L

        fun cost(env: Envelope): Long = env.serializedSize + ENVELOPE_OVERHEAD
    }
}
