package io.libp2p.pubsub.gossip

import io.libp2p.core.Host
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Stops every host, then rethrows the first failure with the next ones added as suppressed
 */
internal fun stopAll(vararg hosts: Host) {
    val failures = hosts.mapNotNull { runCatching { it.stop().get(5, TimeUnit.SECONDS) }.exceptionOrNull() }
    failures.firstOrNull()?.also { first ->
        failures.drop(1).forEach(first::addSuppressed)
        throw first
    }
}

/**
 * Waits up to 10 seconds for [predicate] to hold
 */
internal fun waitFor(predicate: () -> Boolean) {
    for (i in 0..100) {
        if (predicate()) return
        Thread.sleep(100)
    }
    throw TimeoutException("Timeout waiting for condition")
}
