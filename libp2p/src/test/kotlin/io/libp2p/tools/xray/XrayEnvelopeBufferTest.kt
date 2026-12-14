package io.libp2p.tools.xray

import com.google.protobuf.ByteString
import io.libp2p.tools.xray.pb.XrayProto.Envelope
import io.libp2p.tools.xray.pb.XrayProto.StreamChunk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class XrayEnvelopeBufferTest {

    private fun env(seq: Long) = Envelope.newBuilder()
        .setSeq(seq)
        .setStreamChunk(StreamChunk.newBuilder().setData(ByteString.copyFrom(ByteArray(100))))
        .build()

    private val cost = XrayEnvelopeBuffer.cost(env(1))
    private val buffer = XrayEnvelopeBuffer(cost * 4)

    @Test
    fun `evicts sent envelopes to make room and fails when only unsent ones are left`() {
        (1L..4).forEach { assertThat(buffer.add(env(it))).isTrue() }
        assertThat(buffer.bytes).isEqualTo(cost * 4)
        assertThat(buffer.add(env(5))).isFalse()

        assertThat(buffer.takeUnsent(cost).map { it.seq }).containsExactly(1L)
        assertThat(buffer.add(env(5))).isTrue()
        assertThat(buffer.floorSeq).isEqualTo(2)
        assertThat(buffer.bytes).isEqualTo(cost * 4)
        assertThat(buffer.takeUnsent(Long.MAX_VALUE).map { it.seq }).containsExactly(2L, 3L, 4L, 5L)
        assertThat(buffer.hasUnsent).isFalse()
    }

    @Test
    fun `rewind replays from the requested seq when it is still retained`() {
        (1L..4).forEach { buffer.add(env(it)) }
        buffer.takeUnsent(Long.MAX_VALUE)
        buffer.add(env(5))

        assertThat(buffer.rewind(3, 6)).isTrue()
        assertThat(buffer.floorSeq).isEqualTo(3)
        assertThat(buffer.bytes).isEqualTo(cost * 3)
        assertThat(buffer.takeUnsent(Long.MAX_VALUE).map { it.seq }).containsExactly(3L, 4L, 5L)

        // nothing missing
        assertThat(buffer.rewind(6, 6)).isTrue()
        assertThat(buffer.hasUnsent).isFalse()
    }

    @Test
    fun `rewind fails for seqs that are no longer retained`() {
        (1L..4).forEach { buffer.add(env(it)) }
        buffer.takeUnsent(Long.MAX_VALUE)
        buffer.add(env(5))

        assertThat(buffer.rewind(1, 6)).isFalse()
        assertThat(buffer.rewind(7, 6)).isFalse()
        assertThat(buffer.takeUnsent(Long.MAX_VALUE).map { it.seq }).containsExactly(5L)

        buffer.clear(6)
        assertThat(buffer.bytes).isZero()
        assertThat(buffer.rewind(5, 6)).isFalse()
        assertThat(buffer.rewind(6, 6)).isTrue()
    }
}
