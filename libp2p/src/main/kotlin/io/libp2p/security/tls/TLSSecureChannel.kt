package io.libp2p.security.tls

import crypto.pb.Crypto
import io.libp2p.core.*
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.crypto.PrivKey
import io.libp2p.core.crypto.PubKey
import io.libp2p.core.crypto.unmarshalPublicKey
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolDescriptor
import io.libp2p.core.multistream.ProtocolId
import io.libp2p.core.mux.NegotiatedStreamMuxer
import io.libp2p.core.mux.StreamMuxer
import io.libp2p.core.security.SecureChannel
import io.libp2p.crypto.Libp2pCrypto
import io.libp2p.crypto.keys.EcdsaPublicKey
import io.libp2p.crypto.keys.Ed25519PublicKey
import io.libp2p.crypto.keys.generateEcdsaKeyPair
import io.libp2p.crypto.keys.generateEd25519KeyPair
import io.libp2p.etc.REMOTE_PEER_ID
import io.libp2p.security.InvalidRemotePubKey
import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.handler.ssl.ApplicationProtocolConfig
import io.netty.handler.ssl.ClientAuth
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslHandler
import io.netty.handler.ssl.SslProvider
import org.bouncycastle.asn1.*
import org.bouncycastle.asn1.edec.EdECObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.jcajce.interfaces.EdDSAPublicKey
import org.bouncycastle.operator.ContentVerifierProvider
import org.bouncycastle.operator.DefaultDigestAlgorithmIdentifierFinder
import org.bouncycastle.operator.bc.BcECContentVerifierProviderBuilder
import org.bouncycastle.operator.bc.BcEdDSAContentVerifierProviderBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import java.time.Instant
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.X509TrustManager

private val log = Logger.getLogger(TlsSecureChannel::class.java.name)

const val NoEarlyMuxerNegotiationEntry = "libp2p"
const val SetupHandlerName = "TlsSetup"
val certificatePrefix = "libp2p-tls-handshake:".encodeToByteArray()

class TlsSecureChannel(private val localKey: PrivKey, private val muxers: List<StreamMuxer>, private val certAlgorithm: String) :
    SecureChannel {

    constructor(localKey: PrivKey, muxerIds: List<StreamMuxer>) : this(localKey, muxerIds, "ECDSA") {}

    companion object {
        const val announce = "/tls/1.0.0"

        @JvmStatic
        fun ECDSA(localKey: PrivKey, muxerIds: List<StreamMuxer>): TlsSecureChannel {
            return TlsSecureChannel(localKey, muxerIds, "ECDSA")
        }
    }

    override val protocolDescriptor = ProtocolDescriptor(announce)

    fun initChannel(ch: P2PChannel): CompletableFuture<SecureChannel.Session> {
        return initChannel(ch, "")
    }

    override fun initChannel(
        ch: P2PChannel,
        selectedProtocol: String
    ): CompletableFuture<SecureChannel.Session> {
        val handshakeComplete = CompletableFuture<SecureChannel.Session>()
        ch.pushHandler(SetupHandlerName, ChannelSetup(localKey, muxers, certAlgorithm, ch, handshakeComplete))
        return handshakeComplete
    }
}

fun buildTlsHandler(
    localKey: PrivKey,
    expectedRemotePeer: Optional<PeerId>,
    muxers: List<StreamMuxer>,
    certAlgorithm: String,
    isInitiator: Boolean,
    handshakeComplete: CompletableFuture<SecureChannel.Session>,
    ctx: ChannelHandlerContext
): SslHandler {
    val connectionKeys = if (certAlgorithm == "ECDSA") generateEcdsaKeyPair() else generateEd25519KeyPair()
    val javaPrivateKey = getJavaKey(connectionKeys.first)
    val sslContext = (
        if (isInitiator) {
            SslContextBuilder.forClient()
                .keyManager(javaPrivateKey, listOf(buildCert(localKey, connectionKeys.first)))
        } else {
            SslContextBuilder.forServer(javaPrivateKey, listOf(buildCert(localKey, connectionKeys.first)))
                .keyManager(javaPrivateKey, listOf(buildCert(localKey, connectionKeys.first)))
        }
        )
        .protocols(listOf("TLSv1.3"))
        .ciphers(listOf("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256"))
        .clientAuth(ClientAuth.REQUIRE)
        .trustManager(Libp2pTrustManager(expectedRemotePeer))
        // Netty (4.2.18+) verifies the peer hostname ("HTTPS") by default. libp2p certificates
        // carry no hostname: the peer is authenticated by the libp2p extension in
        // Libp2pTrustManager, so hostname verification must stay off.
        .endpointIdentificationAlgorithm(null)
        .sslProvider(SslProvider.OPENSSL)
        .secureRandom(SecureRandom())
        .applicationProtocolConfig(
            ApplicationProtocolConfig(
                ApplicationProtocolConfig.Protocol.ALPN,
                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                muxers.allProtocols + NoEarlyMuxerNegotiationEntry // early muxer negotiation
            )
        )
        .build()
    val handler = sslContext.newHandler(ctx.alloc())
    val handshake = handler.handshakeFuture()
    val engine = handler.engine()
    handshake.addListener { fut ->
        if (!fut.isSuccess) {
            var cause = fut.cause()
            if (cause != null && cause.cause != null) {
                cause = cause.cause
            }
            handshakeComplete.completeExceptionally(cause)
        } else {
            val nextProtocol = handler.applicationProtocol()
            val selectedMuxer = muxers
                .filter { mux ->
                    mux.protocolDescriptor.protocolMatcher.matches(nextProtocol)
                }
                .map { mux ->
                    NegotiatedStreamMuxer(mux, nextProtocol)
                }
                .firstOrNull()
            val remoteIdentity = verifyAndExtractIdentity(engine.session.peerCertificates)
            handshakeComplete.complete(
                SecureChannel.Session(
                    PeerId.fromPubKey(localKey.publicKey()),
                    remoteIdentity.peerId,
                    remoteIdentity.pubKey,
                    selectedMuxer
                )
            )
            ctx.fireChannelActive()
        }
    }
    return handler
}

private val <T : ProtocolBinding<*>> List<T>.allProtocols: List<ProtocolId> get() =
    this.flatMap { it.protocolDescriptor.announceProtocols }

private class ChannelSetup(
    private val localKey: PrivKey,
    private val muxers: List<StreamMuxer>,
    private val certAlgorithm: String,
    private val ch: P2PChannel,
    private val handshakeComplete: CompletableFuture<SecureChannel.Session>
) : SimpleChannelInboundHandler<ByteBuf>() {
    private var activated = false

    override fun channelActive(ctx: ChannelHandlerContext) {
        if (!activated) {
            activated = true
            val expectedRemotePeerId = ctx.channel().attr(REMOTE_PEER_ID).get()
            val handler = buildTlsHandler(
                localKey,
                Optional.ofNullable(expectedRemotePeerId),
                muxers,
                certAlgorithm,
                ch.isInitiator,
                handshakeComplete,
                ctx
            )
            ctx.channel().pipeline().addLast(handler)
            handler.sslCloseFuture().addListener { _ -> ctx.close() }
            ctx.channel().pipeline().remove(SetupHandlerName)
        }
    }

    override fun channelRead0(ctx: ChannelHandlerContext, msg: ByteBuf) {
        // it seems there is no guarantee from Netty that channelActive() must be called before channelRead()
        channelActive(ctx)
        ctx.fireChannelRead(msg)
        ctx.fireChannelActive()
    }

    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        handshakeComplete.completeExceptionally(cause)
        log.log(Level.FINE, "TLS setup failed", cause)
        ctx.channel().close()
    }

    override fun channelUnregistered(ctx: ChannelHandlerContext) {
        handshakeComplete.completeExceptionally(ConnectionClosedException("Connection was closed ${ctx.channel()}"))
        super.channelUnregistered(ctx)
    }
}

class Libp2pTrustManager(private val expectedRemotePeer: Optional<PeerId>) : X509TrustManager {
    var remoteCert: Certificate?

    init {
        remoteCert = null
    }
    override fun checkClientTrusted(certs: Array<out X509Certificate>?, authType: String?) {
        if (certs?.size != 1) {
            throw CertificateException()
        }
        val cert = certs.get(0)
        remoteCert = cert
        val claimedPeerId = verifyAndExtractPeerId(arrayOf(cert))
        if (expectedRemotePeer.map { ex -> !ex.equals(claimedPeerId) }.orElse(false)) {
            throw InvalidRemotePubKey()
        }
    }

    override fun checkServerTrusted(certs: Array<out X509Certificate>?, authType: String?) {
        checkClientTrusted(certs, authType)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> {
        return arrayOf()
    }
}

fun getJavaKey(priv: PrivKey): PrivateKey {
    if (priv.keyType == Crypto.KeyType.Ed25519) {
        val kf = KeyFactory.getInstance("Ed25519", Libp2pCrypto.provider)
        val privKeyInfo =
            PrivateKeyInfo(AlgorithmIdentifier(EdECObjectIdentifiers.id_Ed25519), DEROctetString(priv.raw()))
        val pkcs8KeySpec = PKCS8EncodedKeySpec(privKeyInfo.encoded)
        return kf.generatePrivate(pkcs8KeySpec)
    }
    if (priv.keyType == Crypto.KeyType.ECDSA) {
        val kf = KeyFactory.getInstance("ECDSA", Libp2pCrypto.provider)
        val pkcs8KeySpec = PKCS8EncodedKeySpec(priv.raw())
        return kf.generatePrivate(pkcs8KeySpec)
    }

    if (priv.keyType == Crypto.KeyType.RSA) {
        throw IllegalStateException("Unimplemented RSA key support for TLS")
    }
    throw IllegalArgumentException("Unsupported TLS key type:" + priv.keyType)
}

fun getAsn1EncodedPublicKey(pub: PubKey): ByteArray {
    if (pub.keyType == Crypto.KeyType.Ed25519) {
        return SubjectPublicKeyInfo(AlgorithmIdentifier(EdECObjectIdentifiers.id_Ed25519), pub.raw()).encoded
    }
    if (pub.keyType == Crypto.KeyType.ECDSA) {
        return (pub as EcdsaPublicKey).javaKey().encoded
    }
    throw IllegalArgumentException("Unsupported TLS key type:" + pub.keyType)
}

fun getContentVerifier(bcX509Cert: X509CertificateHolder): ContentVerifierProvider {
    if (bcX509Cert.signatureAlgorithm.equals(AlgorithmIdentifier(ASN1ObjectIdentifier("1.3.101.112")))) {
        return BcEdDSAContentVerifierProviderBuilder().build(bcX509Cert)
    }
    return BcECContentVerifierProviderBuilder(DefaultDigestAlgorithmIdentifierFinder()).build(bcX509Cert)
}

/**
 * The libp2p identity that a TLS peer asserts via the libp2p certificate extension.
 *
 * Both [peerId] and [pubKey] are derived from the SAME unmarshalled libp2p host public key
 * embedded in the certificate extension (OID 1.3.6.1.4.1.53594.1.1). This guarantees the
 * invariant `PeerId.fromPubKey(pubKey) == peerId`, which downstream consumers
 * (e.g. signed-record verification) rely on.
 */
data class TlsPeerIdentity(val peerId: PeerId, val pubKey: PubKey)

/** Thrown by [verifyAndExtractIdentity] when the peer's certificate is not acceptable. */
class InvalidTlsCertificateException(message: String) : IllegalStateException(message)

/**
 * Validate a peer's libp2p TLS certificate (chain of exactly one self-signed cert) and
 * return the libp2p identity (peer id + libp2p host public key) carried in its extension.
 *
 * Validation steps mirror the libp2p TLS specification:
 *  - extract the libp2p host public key + signature from the extension (OID 1.3.6.1.4.1.53594.1.1);
 *  - verify the signature is over `certificatePrefix || cert.subjectPublicKeyInfo` using the libp2p key;
 *  - verify the cert's self-signature using its (ephemeral) subject key;
 *  - check the cert's validity period.
 */
fun verifyAndExtractIdentity(chain: Array<Certificate>): TlsPeerIdentity {
    if (chain.size != 1) {
        throw InvalidTlsCertificateException("Cert chain must have exactly 1 element!")
    }
    val cert = chain.get(0)
    // peerid is in the certificate extension
    val bcCert = org.bouncycastle.asn1.x509.Certificate
        .getInstance(ASN1Primitive.fromByteArray(cert.getEncoded()))
    val bcX509Cert = X509CertificateHolder(bcCert)
    val libp2pOid = ASN1ObjectIdentifier("1.3.6.1.4.1.53594.1.1")
    val extension = bcX509Cert.extensions.getExtension(libp2pOid)
    if (extension == null) {
        throw InvalidTlsCertificateException("Certificate extension not present!")
    }
    if (bcX509Cert.criticalExtensionOIDs.any { it != libp2pOid }) {
        throw InvalidTlsCertificateException("Certificate contains an unsupported critical extension!")
    }
    val input = ASN1InputStream(extension.extnValue.encoded)
    val wrapper = input.readObject() as DEROctetString
    val seq = ASN1InputStream(wrapper.octets).readObject() as DLSequence
    val pubKeyProto = (seq.getObjectAt(0) as DEROctetString).octets
    val signature = (seq.getObjectAt(1) as DEROctetString).octets
    val pubKey = unmarshalPublicKey(pubKeyProto)

    val pubKeyAsn1 = bcCert.subjectPublicKeyInfo.encoded
    if (!pubKey.verify(certificatePrefix.plus(pubKeyAsn1), signature)) {
        throw InvalidTlsCertificateException("Invalid signature on TLS certificate extension!")
    }

    if (!bcX509Cert.isSignatureValid(getContentVerifier(bcX509Cert))) {
        throw InvalidTlsCertificateException("TLS certificate has invalid signature!")
    }
    val now = Date()
    if (bcCert.endDate.date.before(now)) {
        throw InvalidTlsCertificateException("TLS certificate has expired!")
    }
    if (bcCert.startDate.date.after(now)) {
        throw InvalidTlsCertificateException("TLS certificate is not valid yet!")
    }
    return TlsPeerIdentity(PeerId.fromPubKey(pubKey), pubKey)
}

/**
 * Backwards-compatible helper that returns only the [PeerId] portion of [verifyAndExtractIdentity].
 *
 * Prefer [verifyAndExtractIdentity] at session-construction sites so that the libp2p pubkey
 * can be exposed via `SecureChannel.Session.remotePubKey` without re-parsing the certificate.
 */
fun verifyAndExtractPeerId(chain: Array<Certificate>): PeerId =
    verifyAndExtractIdentity(chain).peerId

fun getAlgorithmName(oid: String): String {
    if ("1.2.840.113549.1.1.1".equals(oid)) {
        return "RSA"
    }
    if ("1.2.840.10045.2.1".equals(oid)) {
        return "EC"
    }
    if ("1.2.840.10040.4.1".equals(oid)) {
        return "DSA"
    }
    return oid
}

fun getLibp2pKeyFromCert(publicKeyInfo: SubjectPublicKeyInfo): PubKey {
    val spec = X509EncodedKeySpec(publicKeyInfo.encoded)
    val algorithmName = getAlgorithmName(publicKeyInfo.getAlgorithm().getAlgorithm().getId())
    val pub = KeyFactory.getInstance(algorithmName, Libp2pCrypto.provider).generatePublic(spec)
    if (pub.algorithm.equals("EdDSA") || pub.algorithm.equals("Ed25519")) {
        val raw = (pub as EdDSAPublicKey).pointEncoding
        return Ed25519PublicKey(Ed25519PublicKeyParameters(raw))
    }
    if (pub.algorithm.equals("EC")) {
        return EcdsaPublicKey(pub as ECPublicKey)
    }
    if (pub.algorithm.equals("RSA")) {
        throw IllegalStateException("Unimplemented RSA public key support for TLS")
    }
    throw IllegalStateException("Unsupported key type: " + pub.algorithm)
}

fun getPublicKeyFromCert(chain: Array<Certificate>): PubKey {
    if (chain.size != 1) {
        throw java.lang.IllegalStateException("Cert chain must have exactly 1 element!")
    }
    val cert = chain.get(0)
    val bcCert = org.bouncycastle.asn1.x509.Certificate
        .getInstance(ASN1Primitive.fromByteArray(cert.getEncoded()))

    return getLibp2pKeyFromCert(bcCert.subjectPublicKeyInfo)
}

/** Build a self signed cert, with an extension containing the host key + sig(cert public key)
 *
 */
fun buildCert(hostKey: PrivKey, subjectKey: PrivKey): X509Certificate {
    val publicKeyAsn1 = getAsn1EncodedPublicKey(subjectKey.publicKey())
    val subPubKeyInfo = SubjectPublicKeyInfo.getInstance(publicKeyAsn1)

    val now = Instant.now()
    val validFrom = Date.from(now.minusSeconds(3600))
    val oneYear = 60L * 60 * 24 * 365
    val validTo = Date.from(now.plusSeconds(oneYear))
    val issuer = X500Name("O=Peergos,L=Oxford,C=UK")
    val subject = issuer

    val signature = hostKey.sign(certificatePrefix.plus(publicKeyAsn1))
    val hostPublicProto = hostKey.publicKey().bytes()
    val extension = DERSequence(arrayOf(DEROctetString(hostPublicProto), DEROctetString(signature)))

    var certBuilder = X509v3CertificateBuilder(
        issuer,
        BigInteger.valueOf(now.toEpochMilli()),
        validFrom,
        validTo,
        subject,
        subPubKeyInfo
    ).addExtension(ASN1ObjectIdentifier("1.3.6.1.4.1.53594.1.1"), true, extension)
    val sigAlg = when (subjectKey.keyType) {
        Crypto.KeyType.Ed25519 -> "Ed25519"
        Crypto.KeyType.ECDSA -> "SHA256withECDSA"
        else -> throw IllegalStateException("Unsupported certificate key type: " + subjectKey.keyType)
    }
    val signer = JcaContentSignerBuilder(sigAlg)
        .setProvider(Libp2pCrypto.provider)
        .build(getJavaKey(subjectKey))
    return JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))
}
