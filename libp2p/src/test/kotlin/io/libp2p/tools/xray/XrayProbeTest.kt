package io.libp2p.tools.xray

import io.libp2p.core.Host
import io.libp2p.core.PeerId
import io.libp2p.core.dsl.Builder
import io.libp2p.core.dsl.host
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.pubsub.Subscriber
import io.libp2p.core.pubsub.Topic
import io.libp2p.etc.types.toByteArray
import io.libp2p.etc.types.toByteBuf
import io.libp2p.pubsub.gossip.Gossip
import io.libp2p.tools.xray.pb.XrayProto.ClientHello
import io.libp2p.tools.xray.pb.XrayProto.Direction
import io.libp2p.tools.xray.pb.XrayProto.Envelope
import io.libp2p.tools.xray.pb.XrayProto.ServerHello
import io.libp2p.transport.quic.QuicTransport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import pubsub.pb.Rpc
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class XrayProbeTest {

    /** Minimal ingest backend: one envelope list per accepted session. */
    private class FakeIngest : AutoCloseable {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val sessions = CopyOnWriteArrayList<CopyOnWriteArrayList<Envelope>>()
        val hellos = CopyOnWriteArrayList<ClientHello>()

        @Volatile
        var current: Socket? = null

        init {
            Thread {
                while (!server.isClosed) {
                    val s = try {
                        server.accept()
                    } catch (ignored: IOException) {
                        return@Thread
                    }
                    current = s
                    try {
                        val input = BufferedInputStream(s.getInputStream())
                        hellos += XrayWire.read(input, XrayWire.CLIENT_HELLO, ClientHello.parser())
                        XrayWire.write(
                            s.getOutputStream(),
                            XrayWire.SERVER_HELLO,
                            ServerHello.newBuilder().setProtocolVersion(XrayWire.INGEST_PROTOCOL_VERSION).setSourceId("src").build()
                        )
                        val envs = CopyOnWriteArrayList<Envelope>().also { sessions += it }
                        while (true) envs += XrayWire.read(input, XrayWire.ENVELOPE, Envelope.parser())
                    } catch (ignored: IOException) {
                        s.close()
                    }
                }
            }.apply { isDaemon = true }.start()
        }

        val address get() = "127.0.0.1:${server.localPort}"

        override fun close() = server.close()
    }

    /** Decodes a session the way the xray processor does. */
    private class Decoded(envs: List<Envelope>) {
        val protocols = mutableMapOf<Long, String>()
        val data = mutableMapOf<Pair<Long, Direction>, ByteArrayOutputStream>()

        init {
            assertThat(envs.first().hasSnapshotStart()).isTrue()
            val strings = mutableMapOf<Int, String>()
            var lastSeq = 0L
            for (env in envs) {
                if (env.seq != 0L) {
                    assertThat(env.seq).isGreaterThan(lastSeq)
                    lastSeq = env.seq
                }
                when {
                    env.hasStringDef() -> strings[env.stringDef.id] = env.stringDef.value
                    env.hasStreamUpsert() -> protocols[env.streamUpsert.streamAlias] = strings.getValue(env.streamUpsert.protocolId)
                    env.hasStreamChunk() -> {
                        val alias = env.streamChunk.streamAlias
                        assertThat(protocols).describedAs("StreamUpsert precedes chunks").containsKey(alias)
                        data.getOrPut(alias to env.streamChunk.direction) { ByteArrayOutputStream() }
                            .write(env.streamChunk.data.toByteArray())
                    }
                }
            }
        }

        /** Parses all meshsub bytes of [dir] as varint-delimited RPCs; fails on any leftover bytes. */
        fun meshsubRpcs(dir: Direction): List<Rpc.RPC> =
            data.filterKeys { (alias, d) -> d == dir && protocols.getValue(alias).startsWith("/meshsub/") }
                .values.flatMap { bytes ->
                    val input = ByteArrayInputStream(bytes.toByteArray())
                    generateSequence { Rpc.RPC.parseDelimitedFrom(input) }.toList()
                        .also { assertThat(input.available()).isZero() }
                }

        fun published(dir: Direction): List<String> =
            meshsubRpcs(dir).flatMap { it.publishList }.map { String(it.data.toByteArray()) }
    }

    private val topic = Topic("/eth2/00000000/beacon_attestation_0/ssz_snappy")

    private fun Builder.transport(quic: Boolean, listen: String?) {
        if (quic) secureTransports { add { k, p -> QuicTransport.ECDSA(k, p) } }
        if (listen != null) network { listen(listen) }
    }

    /** Polls [predicate]; a failure while polling (e.g. a read split mid-RPC) just means "not yet". */
    private fun waitFor(predicate: () -> Boolean) {
        var lastError: Throwable? = null
        repeat(100) {
            try {
                if (predicate()) return
            } catch (e: Throwable) {
                lastError = e
            }
            Thread.sleep(100)
        }
        throw TimeoutException("Timeout waiting for condition").also { e -> lastError?.let { e.initCause(it) } }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `probe captures aligned meshsub bytes`(quic: Boolean) {
        val port = Random().nextInt(20_000) + 20_000
        val listenAddr = if (quic) "/ip4/127.0.0.1/udp/$port/quic-v1" else "/ip4/127.0.0.1/tcp/$port"
        val gossip1 = Gossip()
        val gossip2 = Gossip()
        val received1 = CopyOnWriteArrayList<String>()
        val received2 = CopyOnWriteArrayList<String>()

        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                val host1: Host = host {
                    transport(quic, null)
                    protocols { +gossip1 }
                    probe.install(this)
                }
                val host2: Host = host {
                    transport(quic, listenAddr)
                    protocols { +gossip2 }
                }
                try {
                    host1.start().get(5, TimeUnit.SECONDS)
                    host2.start().get(5, TimeUnit.SECONDS)
                    probe.start(host1.peerId)
                    assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()

                    gossip1.subscribe(Subscriber { received1 += String(it.data.toByteArray()) }, topic)
                    gossip2.subscribe(Subscriber { received2 += String(it.data.toByteArray()) }, topic)
                    host1.network.connect(host2.peerId, Multiaddr(listenAddr)).get(10, TimeUnit.SECONDS)
                    waitFor { gossip1.getPeerTopics().join().values.flatten().contains(topic) }
                    waitFor { gossip2.getPeerTopics().join().values.flatten().contains(topic) }

                    fun exchange(tag: String) {
                        gossip1.createPublisher(null).publish("out-$tag".toByteArray().toByteBuf(), topic).get(5, TimeUnit.SECONDS)
                        gossip2.createPublisher(null).publish("in-$tag".toByteArray().toByteBuf(), topic).get(5, TimeUnit.SECONDS)
                        waitFor { "out-$tag" in received2 && "in-$tag" in received1 }
                        waitFor {
                            val decoded = Decoded(ingest.sessions.last())
                            "out-$tag" in decoded.published(Direction.DIRECTION_OUT) &&
                                "in-$tag" in decoded.published(Direction.DIRECTION_IN)
                        }
                    }

                    exchange("1")
                    assertThat(ingest.hellos.first().peerId.toByteArray()).isEqualTo(host1.peerId.bytes)
                    assertThat(ingest.hellos.first().clientName).isEqualTo("jvm-libp2p-test")

                    // drop the ingest connection: the probe must reconnect and resend a snapshot
                    // containing the already open meshsub streams
                    ingest.current!!.close()
                    waitFor { ingest.sessions.size == 2 && ingest.sessions[1].any { it.hasSnapshotEnd() } }
                    val snapshot = ingest.sessions[1].takeWhile { !it.hasSnapshotEnd() }
                    assertThat(snapshot).allMatch { it.seq == 0L }
                    assertThat(Decoded(snapshot).protocols.values).anyMatch { it.startsWith("/meshsub/") }
                    exchange("2")

                    val all = ingest.sessions.flatten()
                    assertThat(all).noneMatch {
                        it.hasStreamChunk() && String(it.streamChunk.data.toByteArray()).contains("/multistream/")
                    }
                } finally {
                    host1.stop().get(5, TimeUnit.SECONDS)
                    host2.stop().get(5, TimeUnit.SECONDS)
                }
            }
        }
    }

    @Test
    fun `probe reconnects when the backend drops an idle connection`() {
        FakeIngest().use { ingest ->
            XrayProbe(ingest.address, "jvm-libp2p-test").use { probe ->
                probe.start(PeerId.random())
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()

                // nothing is emitted from here on, so the probe never writes to the dropped connection
                ingest.current!!.close()
                waitFor { ingest.sessions.size == 2 && ingest.sessions[1].any { it.hasSnapshotEnd() } }
            }
        }
    }

    /**
     * Manual end-to-end run against a real xray backend (`xray --ingest=<XRAY_INGEST>`):
     * exchanges gossip between a probed host and a peer over TCP and QUIC for XRAY_E2E_SECONDS.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "XRAY_INGEST", matches = ".+")
    fun `e2e against xray backend`() {
        val seconds = System.getenv("XRAY_E2E_SECONDS")?.toLong() ?: 30
        val port = Random().nextInt(20_000) + 20_000
        val addrs = listOf("/ip4/127.0.0.1/tcp/$port", "/ip4/127.0.0.1/udp/$port/quic-v1")
        val gossips = List(3) { Gossip() }
        XrayProbe(System.getenv("XRAY_INGEST"), "jvm-libp2p/xray-e2e").use { probe ->
            val probed = host {
                transport(true, null)
                protocols { +gossips[0] }
                probe.install(this)
            }
            val peers = addrs.mapIndexed { i, addr ->
                host {
                    transport(addr.contains("quic"), addr)
                    protocols { +gossips[i + 1] }
                }
            }
            val hosts = listOf(probed) + peers
            try {
                hosts.forEach { it.start().get(5, TimeUnit.SECONDS) }
                probe.start(probed.peerId)
                assertThat(probe.awaitAttach(Duration.ofSeconds(5))).isTrue()
                gossips.forEach { it.subscribe(Subscriber { }, topic) }
                peers.zip(addrs).forEach { (peer, addr) ->
                    probed.network.connect(peer.peerId, Multiaddr(addr)).get(10, TimeUnit.SECONDS)
                }
                val publishers = gossips.map { it.createPublisher(null) }
                val end = System.currentTimeMillis() + seconds * 1000
                var i = 0
                while (System.currentTimeMillis() < end) {
                    publishers.forEachIndexed { idx, p -> p.publish(ByteArray(200) { (i + idx).toByte() }.toByteBuf(), topic) }
                    i++
                    Thread.sleep(200)
                }
                assertThat(probe.dropped).isZero()
            } finally {
                hosts.forEach { it.stop().get(5, TimeUnit.SECONDS) }
            }
        }
    }
}
