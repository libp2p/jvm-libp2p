package io.libp2p.transport.quic

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.socket.DatagramPacket
import io.netty.handler.codec.quic.QuicTokenHandler
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// A client may send an Initial carrying an address validation token that another server issued:
// rust-libp2p (quinn) caches NEW_TOKEN tokens under one server name for every peer. Netty's QUIC
// server codec drops any Initial whose token its QuicTokenHandler rejects, so such a dial times out.
// RFC 9000 section 8.1.3 says a server that cannot validate a token should proceed as if there was
// none, "including potentially sending a Retry packet". Netty cannot ignore a token, so we answer
// those Initials with a Retry carrying a token of ours (ForeignTokenRetryHandler), and accept our
// own tokens in the codec (QuicRetryTokenHandler).

private const val QUIC_V1 = 0x00000001
private const val MIN_INITIAL_DATAGRAM_SIZE = 1200
private const val MIN_ORIGINAL_DCID_LENGTH = 8
private const val MAX_CID_LENGTH = 20

private const val TOKEN_MAGIC: Byte = 0x52
private const val TOKEN_MAC_LENGTH = 16
private const val TOKEN_ISSUED_AT_OFFSET = 1
private const val TOKEN_MAC_OFFSET = TOKEN_ISSUED_AT_OFFSET + 8
private const val TOKEN_ODCID_OFFSET = TOKEN_MAC_OFFSET + TOKEN_MAC_LENGTH
private val TOKEN_LIFETIME_NANOS = TimeUnit.SECONDS.toNanos(10)

// RFC 9001 section 5.8
private val RETRY_INTEGRITY_KEY = hexToBytes("be0c690b9f66575a1d766b54e368c84e")
private val RETRY_INTEGRITY_NONCE = hexToBytes("461599d35d632bf2239825bb")
private const val RETRY_INTEGRITY_TAG_BITS = 128

private fun hexToBytes(hex: String) =
    ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/**
 * Issues and validates the address validation tokens we put in Retry packets. A token is
 * `magic | issuedAt | mac | odcid`: the MAC (HMAC-SHA256 with a random per-instance key, truncated)
 * covers issuedAt, the client address and port, the connection ID the client must send it to (the
 * source connection ID of our Retry) and the client's original destination connection ID, which
 * the codec reads at [TOKEN_ODCID_OFFSET] to hand to quiche. Tokens expire after 10 seconds.
 *
 * Thread-safe: one instance serves every listener of a transport.
 */
internal class QuicRetryTokenHandler(
    private val nanoClock: () -> Long = System::nanoTime
) : QuicTokenHandler {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")

    fun newToken(address: InetSocketAddress, retryScid: ByteArray, odcid: ByteArray): ByteArray {
        val issuedAt = nanoClock()
        return ByteBuffer.allocate(TOKEN_ODCID_OFFSET + odcid.size)
            .put(TOKEN_MAGIC)
            .putLong(issuedAt)
            .put(mac(issuedAt, address, retryScid, odcid))
            .put(odcid)
            .array()
    }

    /**
     * Returns the offset of the original destination connection ID in [token] if we issued it to
     * [address] for packets sent to [dcid] and it has not expired, or -1 otherwise.
     */
    fun validate(token: ByteBuf, address: InetSocketAddress, dcid: ByteBuf): Int {
        if (!isOurs(token, address, dcid)) return -1
        val age = nanoClock() - token.getLong(token.readerIndex() + TOKEN_ISSUED_AT_OFFSET)
        return if (age in 0..TOKEN_LIFETIME_NANOS) TOKEN_ODCID_OFFSET else -1
    }

    /** Whether we issued [token] to [address] for packets sent to [dcid], whatever its age. */
    fun isOurs(token: ByteBuf, address: InetSocketAddress, dcid: ByteBuf): Boolean {
        val length = token.readableBytes()
        if (length !in TOKEN_ODCID_OFFSET + MIN_ORIGINAL_DCID_LENGTH..maxTokenLength()) return false
        val start = token.readerIndex()
        if (token.getByte(start) != TOKEN_MAGIC) return false
        val issuedAt = token.getLong(start + TOKEN_ISSUED_AT_OFFSET)
        val tokenMac = ByteArray(TOKEN_MAC_LENGTH).also { token.getBytes(start + TOKEN_MAC_OFFSET, it) }
        val odcid = ByteArray(length - TOKEN_ODCID_OFFSET).also { token.getBytes(start + TOKEN_ODCID_OFFSET, it) }
        val retryScid = ByteArray(dcid.readableBytes()).also { dcid.getBytes(dcid.readerIndex(), it) }
        return MessageDigest.isEqual(tokenMac, mac(issuedAt, address, retryScid, odcid))
    }

    private fun mac(issuedAt: Long, address: InetSocketAddress, retryScid: ByteArray, odcid: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        mac.update(ByteBuffer.allocate(8 + 2).putLong(issuedAt).putShort(address.port.toShort()).array())
        mac.update(address.address.address)
        mac.update(retryScid.size.toByte())
        mac.update(retryScid)
        mac.update(odcid)
        return mac.doFinal().copyOf(TOKEN_MAC_LENGTH)
    }

    // Tokens are only issued in Retry packets sent by ForeignTokenRetryHandler, never by the codec.
    override fun writeToken(out: ByteBuf, dcid: ByteBuf, address: InetSocketAddress): Boolean = false

    // Netty calls the overload below, which also knows the destination connection ID the token is
    // bound to. Without it a token cannot be checked.
    override fun validateToken(token: ByteBuf, address: InetSocketAddress): Int = -1

    override fun validateToken(
        token: ByteBuf,
        address: InetSocketAddress,
        dcid: ByteBuf
    ): QuicTokenHandler.TokenValidationResult {
        val offset = validate(token, address, dcid)
        return if (offset < 0) {
            QuicTokenHandler.TokenValidationResult.invalidToken()
        } else {
            QuicTokenHandler.TokenValidationResult.odcidFromToken(offset)
        }
    }

    override fun maxTokenLength(): Int = TOKEN_ODCID_OFFSET + MAX_CID_LENGTH
}

/**
 * Sits in front of the QUIC server codec on a listener channel. A QUIC v1 Initial that carries a
 * token we did not issue is answered with a Retry (RFC 9000 section 17.2.5) carrying one of ours
 * and dropped; every other datagram is passed on untouched, so clients without a token connect
 * without the extra round trip.
 *
 * An Initial carrying one of our tokens is passed on even once the token has expired: a client
 * puts it in every Initial after our Retry, including retransmits to a connection the codec has
 * already created, and the codec routes those by connection ID. The codec still refuses an expired
 * token for a new connection.
 *
 * [retryScidLength] must be the codec's local connection ID length: after the Retry, the client
 * sends to the Retry's source connection ID, and the codec uses that as the connection's own ID.
 */
internal class ForeignTokenRetryHandler(
    private val tokens: QuicRetryTokenHandler,
    private val retryScidLength: Int
) : ChannelInboundHandlerAdapter() {
    private val logger = LoggerFactory.getLogger(ForeignTokenRetryHandler::class.java)
    private val random = SecureRandom()

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        if (msg !is DatagramPacket) {
            ctx.fireChannelRead(msg)
            return
        }
        val sender = msg.sender()
        val retry = try {
            retryFor(msg.content(), sender)
        } catch (e: Throwable) {
            msg.release()
            throw e
        }
        if (retry == null) {
            ctx.fireChannelRead(msg)
            return
        }
        msg.release()
        logger.debug("Sending a Retry to {}, whose Initial carried a token we did not issue", sender)
        ctx.writeAndFlush(DatagramPacket(Unpooled.wrappedBuffer(retry), sender))
    }

    /** Returns the Retry packet to answer [datagram] with, or null to pass it on. */
    private fun retryFor(datagram: ByteBuf, sender: InetSocketAddress): ByteArray? {
        // Clients pad datagrams carrying an Initial to at least 1200 bytes, and that also bounds
        // every header read below, up to the token length.
        if (datagram.readableBytes() < MIN_INITIAL_DATAGRAM_SIZE) return null
        var i = datagram.readerIndex()
        // Long header, fixed bit set, packet type Initial.
        if (datagram.getByte(i).toInt() and 0xF0 != 0xC0) return null
        i += 1
        if (datagram.getInt(i) != QUIC_V1) return null
        i += 4
        val dcidLength = datagram.getUnsignedByte(i).toInt()
        if (dcidLength !in MIN_ORIGINAL_DCID_LENGTH..MAX_CID_LENGTH) return null
        val dcid = datagram.slice(i + 1, dcidLength)
        i += 1 + dcidLength
        val scidLength = datagram.getUnsignedByte(i).toInt()
        if (scidLength > MAX_CID_LENGTH) return null
        val scid = datagram.slice(i + 1, scidLength)
        i += 1 + scidLength
        // Variable-length integer (RFC 9000 section 16).
        val varintLength = 1 shl (datagram.getUnsignedByte(i).toInt() shr 6)
        var tokenLength = datagram.getUnsignedByte(i).toLong() and 0x3F
        for (k in 1 until varintLength) {
            tokenLength = (tokenLength shl 8) or datagram.getUnsignedByte(i + k).toLong()
        }
        i += varintLength
        if (tokenLength == 0L || tokenLength > datagram.writerIndex() - i) return null
        val token = datagram.slice(i, tokenLength.toInt())
        if (tokens.isOurs(token, sender, dcid)) return null

        return retryPacket(sender, dcid.toBytes(), scid.toBytes())
    }

    private fun retryPacket(client: InetSocketAddress, odcid: ByteArray, clientScid: ByteArray): ByteArray {
        val retryScid = ByteArray(retryScidLength).also { random.nextBytes(it) }
        val token = tokens.newToken(client, retryScid, odcid)
        val packet = ByteBuffer.allocate(1 + 4 + 1 + clientScid.size + 1 + retryScid.size + token.size)
            // Long header, fixed bit, packet type Retry, 4 unused (random) bits.
            .put((0xF0 or (random.nextInt() and 0x0F)).toByte())
            .putInt(QUIC_V1)
            .put(clientScid.size.toByte()).put(clientScid)
            .put(retryScid.size.toByte()).put(retryScid)
            .put(token)
            .array()
        return packet + retryIntegrityTag(odcid, packet)
    }

    private fun ByteBuf.toBytes() = ByteArray(readableBytes()).also { getBytes(readerIndex(), it) }
}

/**
 * The Retry Integrity Tag (RFC 9001 section 5.8) of a QUIC v1 Retry packet [retryWithoutTag] sent
 * in answer to an Initial addressed to [odcid].
 */
internal fun retryIntegrityTag(odcid: ByteArray, retryWithoutTag: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
        Cipher.ENCRYPT_MODE,
        SecretKeySpec(RETRY_INTEGRITY_KEY, "AES"),
        GCMParameterSpec(RETRY_INTEGRITY_TAG_BITS, RETRY_INTEGRITY_NONCE)
    )
    cipher.updateAAD(byteArrayOf(odcid.size.toByte()))
    cipher.updateAAD(odcid)
    cipher.updateAAD(retryWithoutTag)
    return cipher.doFinal()
}
