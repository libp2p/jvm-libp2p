package io.libp2p.transport.quic

import io.libp2p.core.Host
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicStreamType
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.config.Configurator
import org.assertj.core.api.Assertions.assertThat
import java.util.concurrent.TimeUnit

/**
 * Stops every host, even when stopping one of them fails, then rethrows the first failure.
 * The timeout covers the default `shutdownGracefully()` of the transport's event loop group
 * (2 s quiet period, 15 s timeout).
 */
internal fun stopAll(hosts: List<Host>) {
    val failures = hosts.mapNotNull { host ->
        runCatching { host.stop().get(20, TimeUnit.SECONDS) }.exceptionOrNull()
    }
    failures.drop(1).forEach { failures.first().addSuppressed(it) }
    failures.firstOrNull()?.let { throw it }
}

internal fun waitUntil(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!condition()) {
        assertThat(System.nanoTime()).describedAs("timed out waiting for condition").isLessThan(deadline)
        Thread.sleep(50)
    }
}

/** Reads the peer's bidirectional stream credit on the channel's event loop, which owns it. */
internal fun QuicChannel.peerAllowedBidiStreams(): Long =
    eventLoop().submit<Long> { peerAllowedStreams(QuicStreamType.BIDIRECTIONAL) }.get(5, TimeUnit.SECONDS)

/**
 * Runs [block] with [loggerName] set to [level], then puts the logging config back exactly as it
 * was: the logger's own LoggerConfig gets its explicit level back, or is removed if it was only
 * created here, so the logger keeps inheriting from its parent afterwards.
 */
internal fun <T> withLogLevel(loggerName: String, level: Level, block: () -> T): T {
    val context = LogManager.getContext(false) as LoggerContext
    val config = context.configuration
    val existing = config.loggers[loggerName]
    val previousLevel = existing?.explicitLevel
    Configurator.setLevel(loggerName, level)
    try {
        return block()
    } finally {
        if (existing == null) {
            config.removeLogger(loggerName)
        } else {
            existing.level = previousLevel
        }
        context.updateLoggers()
    }
}
