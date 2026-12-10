package io.libp2p.transport.quic

import io.libp2p.core.Connection
import io.libp2p.core.crypto.PrivKey
import io.libp2p.crypto.Libp2pCrypto
import io.libp2p.crypto.keys.generateEd25519KeyPair
import io.libp2p.security.tls.InvalidTlsCertificateException
import io.libp2p.security.tls.certificatePrefix
import io.libp2p.security.tls.getAsn1EncodedPublicKey
import io.libp2p.security.tls.getJavaKey
import io.libp2p.tools.TestLogAppender
import io.libp2p.transport.implementation.ConnectionOverNetty
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.LogEvent
import org.assertj.core.api.Assertions.assertThat
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigInteger
import java.security.cert.Certificate
import java.time.Duration
import java.time.Instant
import java.util.Date

/**
 * Libp2pTrustManager validates the peer certificate during the handshake and the server's
 * handshake-waiter checks it again once the channel is active, reading the clock each time. A
 * peer can present a certificate that expires between the two checks, so a rejection at the
 * second check is remote-triggered: it must be logged at debug, not error, and the connection
 * closed. A certificate that was not yet valid is already rejected at the first check, unless the
 * wall clock steps backwards in between; that case is treated the same way.
 *
 * These tests run the server's own handshake-waiter ([QuicTransport.inboundHandshakeWaiter]) in
 * front of [QuicConnectionExceptionHandler], as in the server pipeline, with the peer certificates
 * supplied directly instead of read from a QUIC SSL session. An expired certificate stands in for
 * one that expired just after the handshake, and a not-yet-valid one for the backward clock step.
 */
class QuicInboundCertificateRejectionTest {

    private val hostKey = generateEd25519KeyPair().first
    private val transport = QuicTransport.Ed25519(hostKey, emptyList())
    private val loggers = setOf(
        QuicTransport::class.java.name,
        QuicConnectionExceptionHandler::class.java.name
    )

    @ParameterizedTest
    @ValueSource(strings = ["expired", "not yet valid"])
    fun `certificate rejected after the handshake is logged at debug and closes the channel`(validity: String) {
        val now = Instant.now()
        val cert = when (validity) {
            "expired" -> certificate(notBefore = now - Duration.ofHours(1), notAfter = now - Duration.ofMinutes(1))
            else -> certificate(notBefore = now + Duration.ofMinutes(1), notAfter = now + Duration.ofHours(1))
        }

        val (handshake, events) = activate { arrayOf(cert) }

        assertThat(events.filter { it.level.isMoreSpecificThan(Level.WARN) })
            .describedAs("WARN or ERROR from a QUIC logger")
            .isEmpty()
        assertThat(events).hasSize(1)
        assertThat(events.single().level).isEqualTo(Level.DEBUG)
        assertThat(events.single().loggerName).isEqualTo(QuicTransport::class.java.name)
        assertThat(events.single().thrown).isInstanceOf(InvalidTlsCertificateException::class.java)
        assertThat(handshake.handledConnections).isEmpty()
        assertThat(handshake.activePropagated).isFalse()
        assertThat(handshake.channel.isOpen).isFalse()
        handshake.channel.finishAndReleaseAll()
    }

    @Test
    fun `unexpected failure reading the certificate is logged at error and closes the channel`() {
        val failure = RuntimeException("unexpected")

        val (handshake, events) = activate { throw failure }

        assertThat(events).hasSize(1)
        assertThat(events.single().level).isEqualTo(Level.ERROR)
        assertThat(events.single().loggerName).isEqualTo(QuicTransport::class.java.name)
        assertThat(events.single().message.formattedMessage).isEqualTo("An error during handshake")
        assertThat(events.single().thrown).isSameAs(failure)
        assertThat(handshake.handledConnections).isEmpty()
        assertThat(handshake.activePropagated).isFalse()
        assertThat(handshake.channel.isOpen).isFalse()
        handshake.channel.finishAndReleaseAll()
    }

    private class Handshake(val channel: EmbeddedChannel) {
        val handledConnections = mutableListOf<Connection>()
        var activePropagated = false
    }

    /**
     * Activates a channel whose pipeline is the server's handshake-waiter followed by
     * [QuicConnectionExceptionHandler], with [peerCertificates] as the certificates the peer
     * presented. Returns the events logged by the QUIC loggers during activation.
     */
    private fun activate(peerCertificates: (ChannelHandlerContext) -> Array<Certificate>?): Pair<Handshake, List<LogEvent>> {
        // Not registered yet, so the pipeline is complete before channelActive fires.
        val channel = EmbeddedChannel(false, false)
        val handshake = Handshake(channel)
        val connection = ConnectionOverNetty(channel, transport, false)
        channel.pipeline().addLast(
            transport.inboundHandshakeWaiter(
                connection,
                { handshake.handledConnections += it },
                null,
                peerCertificates
            ),
            QuicConnectionExceptionHandler(),
            object : ChannelInboundHandlerAdapter() {
                override fun channelActive(ctx: ChannelHandlerContext) {
                    handshake.activePropagated = true
                }
            }
        )
        val events = withLogLevel(QuicTransport::class.java.name, Level.DEBUG) {
            withLogLevel(QuicConnectionExceptionHandler::class.java.name, Level.DEBUG) {
                TestLogAppender().install().use { logs ->
                    // EmbeddedChannel fires channelActive on registration.
                    channel.register()
                    channel.runPendingTasks()
                    logs.logs.filter { it.loggerName in loggers }
                }
            }
        }
        return handshake to events
    }

    /** A libp2p TLS certificate for [hostKey], as built by buildCert but with the given validity window. */
    private fun certificate(notBefore: Instant, notAfter: Instant, subjectKey: PrivKey = generateEd25519KeyPair().first): Certificate {
        val publicKeyAsn1 = getAsn1EncodedPublicKey(subjectKey.publicKey())
        val signature = hostKey.sign(certificatePrefix.plus(publicKeyAsn1))
        val extension = DERSequence(arrayOf(DEROctetString(hostKey.publicKey().bytes()), DEROctetString(signature)))
        val name = X500Name("O=libp2p")
        val builder = X509v3CertificateBuilder(
            name,
            BigInteger.ONE,
            Date.from(notBefore),
            Date.from(notAfter),
            name,
            SubjectPublicKeyInfo.getInstance(publicKeyAsn1)
        ).addExtension(ASN1ObjectIdentifier("1.3.6.1.4.1.53594.1.1"), true, extension)
        val signer = JcaContentSignerBuilder("Ed25519").setProvider(Libp2pCrypto.provider).build(getJavaKey(subjectKey))
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }
}
