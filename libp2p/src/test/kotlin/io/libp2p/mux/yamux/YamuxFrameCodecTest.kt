package io.libp2p.mux.yamux

import io.libp2p.etc.types.fromHex
import io.libp2p.etc.types.toByteBuf
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.DecoderException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class YamuxFrameCodecTest {

    private val channel = EmbeddedChannel(YamuxFrameCodec())

    @Test
    fun `decodes a frame that carries several flags`() {
        // version 0, Window Update, flags ACK | FIN, stream 3, delta 0
        channel.writeInbound("000100060000000300000000".fromHex().toByteBuf())

        val frame = channel.readInbound<YamuxFrame>()
        assertThat(frame.type).isEqualTo(YamuxType.WINDOW_UPDATE)
        assertThat(frame.flags).containsExactlyInAnyOrder(YamuxFlag.ACK, YamuxFlag.FIN)
        assertThat(frame.id.id).isEqualTo(3L)
    }

    @Test
    fun `encodes a frame that carries several flags`() {
        val frame = YamuxFrame(
            YamuxId(channel.id(), 3),
            YamuxType.WINDOW_UPDATE,
            setOf(YamuxFlag.ACK, YamuxFlag.FIN),
            0
        )
        channel.writeOutbound(frame)

        val bytes = channel.readOutbound<io.netty.buffer.ByteBuf>()
        val header = ByteArray(12)
        bytes.readBytes(header)
        bytes.release()
        assertThat(header).isEqualTo("000100060000000300000000".fromHex())
    }

    @Test
    fun `rejects a frame with an unknown flag`() {
        assertThrows<DecoderException> {
            channel.writeInbound("000100100000000300000000".fromHex().toByteBuf())
        }
    }
}
