package io.libp2p.transport.quic

import io.libp2p.core.ConnectionHandler
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.crypto.generateKeyPair
import io.libp2p.core.multiformats.Multiaddr
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.channel.socket.DatagramPacket
import io.netty.handler.codec.quic.QuicTokenHandler
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class QuicRetryTest {

    private val client = InetSocketAddress("10.0.0.1", 9000)
    private val server = InetSocketAddress("10.0.0.2", 9001)
    private val odcid = Random.nextBytes(8)
    private val clientScid = Random.nextBytes(8)
    private val retryScid = Random.nextBytes(SCID_LENGTH)

    private var now = 1_000L
    private val tokens = QuicRetryTokenHandler { now }

    @Test
    fun `retry integrity tag matches the RFC 9001 test vector`() {
        // RFC 9001 Appendix A.4
        val retryWithoutTag = hex("ff000000010008f067a5502a4262b5746f6b656e")
        val tag = retryIntegrityTag(hex("8394c8f03e515708"), retryWithoutTag)
        assertThat(tag).isEqualTo(hex("04a265ba2eff4d829058fb3f0f2496ba"))
    }

    @Test
    fun `answers an Initial carrying a foreign token with a Retry`() {
        val channel = channel()
        val initial = initial(dcid = odcid, scid = clientScid, token = Random.nextBytes(90))

        channel.writeInbound(DatagramPacket(Unpooled.wrappedBuffer(initial), server, client))

        assertThat(channel.readInbound<Any>()).isNull()
        val reply = channel.readOutbound<DatagramPacket>()
        assertThat(reply.recipient()).isEqualTo(client)
        val retry = reply.content().toBytes()
        reply.release()
        assertIsRetryFor(retry, tokens, client, SCID_LENGTH)
        assertThat(channel.finish()).isFalse()
    }

    @Test
    fun `a QUIC listener answers an Initial carrying a foreign token with a Retry`() {
        val transport = QuicTransport.ECDSA(generateKeyPair(KeyType.ECDSA).first, emptyList())
        try {
            transport.listen(Multiaddr("/ip4/127.0.0.1/udp/0/quic-v1"), ConnectionHandler { }, null)
                .get(5, TimeUnit.SECONDS)
            val listenAddress = transport.fromMultiaddr(transport.listenAddresses().single())

            DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { socket ->
                socket.soTimeout = 5_000
                val initial = initial(dcid = odcid, scid = clientScid, token = Random.nextBytes(90))
                socket.send(java.net.DatagramPacket(initial, initial.size, listenAddress))

                val reply = java.net.DatagramPacket(ByteArray(1500), 1500)
                socket.receive(reply)

                val retry = reply.data.copyOf(reply.length)
                val clientAddress = socket.localSocketAddress as InetSocketAddress
                assertIsRetryFor(retry, transport.retryTokens, clientAddress, QuicTransport.SERVER_CONNECTION_ID_LENGTH)
            }
        } finally {
            transport.close().get(20, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `passes an Initial carrying our expired token on, which the codec still refuses`() {
        val token = tokens.newToken(client, retryScid, odcid)
        now += TimeUnit.SECONDS.toNanos(10) + 1

        assertPassesThrough(initial(dcid = retryScid, scid = clientScid, token = token))
        assertThat(isValid(token)).isFalse()
    }

    @Test
    fun `releases the datagram when building the Retry fails`() {
        val boom = IllegalStateException("boom")
        val channel = EmbeddedChannel(ForeignTokenRetryHandler(QuicRetryTokenHandler { throw boom }, SCID_LENGTH))
        val datagram = Unpooled.wrappedBuffer(initial(dcid = odcid, scid = clientScid, token = Random.nextBytes(90)))

        assertThatThrownBy { channel.writeInbound(DatagramPacket(datagram, server, client)) }.isSameAs(boom)

        assertThat(datagram.refCnt()).isZero()
        assertThat(channel.readOutbound<Any>()).isNull()
        assertThat(channel.readInbound<Any>()).isNull()
        assertThat(channel.finish()).isFalse()
    }

    @Test
    fun `passes a tokenless Initial on`() {
        assertPassesThrough(initial(dcid = odcid, scid = clientScid, token = ByteArray(0)))
    }

    @Test
    fun `passes an Initial carrying our token on`() {
        val token = tokens.newToken(client, retryScid, odcid)
        assertPassesThrough(initial(dcid = retryScid, scid = clientScid, token = token))
    }

    @Test
    fun `passes a short header packet on`() {
        assertPassesThrough(ByteArray(1200).also { it[0] = 0x40 })
    }

    @Test
    fun `passes a long header packet of another QUIC version on`() {
        val packet = initial(dcid = odcid, scid = clientScid, token = Random.nextBytes(90))
        packet[4] = 2
        assertPassesThrough(packet)
    }

    @Test
    fun `passes a long header packet of another type on`() {
        val packet = initial(dcid = odcid, scid = clientScid, token = Random.nextBytes(90))
        packet[0] = 0xE0.toByte() // Handshake
        assertPassesThrough(packet)
    }

    @Test
    fun `passes an Initial in a datagram under 1200 bytes on`() {
        val packet = initial(dcid = odcid, scid = clientScid, token = Random.nextBytes(90))
        assertPassesThrough(packet.copyOf(1199))
    }

    @Test
    fun `accepts our token and gives the codec the original destination connection id`() {
        val token = tokens.newToken(client, retryScid, odcid)

        assertThat(tokens.validateToken(wrap(token), client, wrap(retryScid)).isValid).isTrue()
        // The codec reads the original destination connection id from this offset to the end.
        val odcidOffset = tokens.validate(wrap(token), client, wrap(retryScid))
        assertThat(token.copyOfRange(odcidOffset, token.size)).isEqualTo(odcid)
    }

    @Test
    fun `accepts our token until it expires`() {
        val token = tokens.newToken(client, retryScid, odcid)

        now += TimeUnit.SECONDS.toNanos(10)
        assertThat(isValid(token)).isTrue()
        now += 1
        assertThat(isValid(token)).isFalse()
    }

    @Test
    fun `rejects a token issued in the future`() {
        val token = tokens.newToken(client, retryScid, odcid)
        now -= 1
        assertThat(isValid(token)).isFalse()
    }

    @Test
    fun `rejects a tampered token`() {
        val token = tokens.newToken(client, retryScid, odcid)
        for (index in token.indices) {
            val tampered = token.copyOf()
            tampered[index] = (tampered[index].toInt() xor 1).toByte()
            assertThat(isValid(tampered)).describedAs("byte $index flipped").isFalse()
        }
    }

    @Test
    fun `rejects our token from another address or port`() {
        val token = tokens.newToken(client, retryScid, odcid)
        assertThat(isValid(token, address = InetSocketAddress("10.0.0.3", client.port))).isFalse()
        assertThat(isValid(token, address = InetSocketAddress(client.address, client.port + 1))).isFalse()
    }

    @Test
    fun `rejects our token sent to another connection id`() {
        val token = tokens.newToken(client, retryScid, odcid)
        assertThat(isValid(token, dcid = Random.nextBytes(SCID_LENGTH))).isFalse()
        assertThat(isValid(token, dcid = retryScid.copyOf(8))).isFalse()
    }

    @Test
    fun `rejects a token another transport issued`() {
        val token = QuicRetryTokenHandler { now }.newToken(client, retryScid, odcid)
        assertThat(isValid(token)).isFalse()
    }

    @Test
    fun `rejects tokens of the wrong length`() {
        val token = tokens.newToken(client, retryScid, odcid)
        assertThat(isValid(token.copyOf(token.size - 1))).isFalse()
        assertThat(isValid(token + 0)).isFalse()
        assertThat(isValid(ByteArray(0))).isFalse()
        assertThat(isValid(Random.nextBytes(46))).isFalse()
        assertThat(isValid(Random.nextBytes(tokens.maxTokenLength() + 1))).isFalse()
    }

    private fun isValid(
        token: ByteArray,
        address: InetSocketAddress = client,
        dcid: ByteArray = retryScid
    ): Boolean {
        val result: QuicTokenHandler.TokenValidationResult = tokens.validateToken(wrap(token), address, wrap(dcid))
        return result.isValid
    }

    /**
     * Asserts [retry] is a QUIC v1 Retry answering an Initial from [clientScid] to [odcid]: sent to
     * the client's SCID, with a new SCID of [scidLength] bytes, a token [tokenHandler] accepts from
     * [clientAddress] for that SCID and that carries [odcid], and a valid integrity tag.
     */
    private fun assertIsRetryFor(
        retry: ByteArray,
        tokenHandler: QuicRetryTokenHandler,
        clientAddress: InetSocketAddress,
        scidLength: Int
    ) {
        var i = 0
        assertThat(retry[i].toInt() and 0xF0).isEqualTo(0xF0) // long header, Retry
        i += 1
        assertThat(retry.copyOfRange(i, i + 4)).isEqualTo(byteArrayOf(0, 0, 0, 1))
        i += 4
        assertThat(retry[i].toInt()).isEqualTo(clientScid.size)
        assertThat(retry.copyOfRange(i + 1, i + 1 + clientScid.size)).isEqualTo(clientScid)
        i += 1 + clientScid.size
        assertThat(retry[i].toInt()).isEqualTo(scidLength)
        val newScid = retry.copyOfRange(i + 1, i + 1 + scidLength)
        i += 1 + scidLength
        val token = retry.copyOfRange(i, retry.size - 16)
        val tag = retry.copyOfRange(retry.size - 16, retry.size)

        assertThat(tag).isEqualTo(retryIntegrityTag(odcid, retry.copyOfRange(0, retry.size - 16)))
        val odcidOffset = tokenHandler.validate(wrap(token), clientAddress, wrap(newScid))
        assertThat(odcidOffset).isGreaterThanOrEqualTo(0)
        assertThat(token.copyOfRange(odcidOffset, token.size)).isEqualTo(odcid)
    }

    private fun channel() = EmbeddedChannel(ForeignTokenRetryHandler(tokens, SCID_LENGTH))

    private fun assertPassesThrough(datagram: ByteArray) {
        val channel = channel()
        channel.writeInbound(DatagramPacket(Unpooled.wrappedBuffer(datagram), server, client))

        assertThat(channel.readOutbound<Any>()).isNull()
        val passed = channel.readInbound<DatagramPacket>()
        assertThat(passed.content().toBytes()).isEqualTo(datagram)
        passed.release()
        assertThat(channel.finish()).isFalse()
    }

    /** A QUIC v1 Initial padded to 1200 bytes. Its payload is not valid, which the handler never reads. */
    private fun initial(dcid: ByteArray, scid: ByteArray, token: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xC3)
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(dcid.size)
        out.write(dcid)
        out.write(scid.size)
        out.write(scid)
        // 2-byte variable-length integer
        out.write(0x40 or (token.size shr 8))
        out.write(token.size and 0xFF)
        out.write(token)
        return out.toByteArray().copyOf(1200)
    }

    private fun wrap(bytes: ByteArray) = Unpooled.wrappedBuffer(bytes)

    private fun ByteBuf.toBytes() = ByteArray(readableBytes()).also { getBytes(readerIndex(), it) }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    companion object {
        private const val SCID_LENGTH = 20
    }
}
