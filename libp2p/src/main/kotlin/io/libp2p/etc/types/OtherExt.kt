package io.libp2p.etc.types

import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KClass

fun Boolean.whenTrue(run: () -> Unit): Boolean {
    if (this) {
        run()
    }
    return this
}

class Deferrable {
    private val actions: MutableList<() -> Unit> = mutableListOf()

    fun defer(f: () -> Unit) {
        actions.add(f)
    }

    fun execute() {
        actions.asReversed().forEach {
            try {
                it()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}

/**
 * Acts like Go defer
 */
fun <T> defer(f: (Deferrable) -> T): T {
    val deferrable = Deferrable()
    try {
        return f(deferrable)
    } finally {
        deferrable.execute()
    }
}

/**
 * This throwable followed by its causes. Unlike Guava's Throwables.getCausalChain, a cause loop
 * (possible through initCause) does not throw: the chain stops before the first repeated throwable.
 */
private fun Throwable.causalChain(): Sequence<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }.takeWhile { seen.add(it) }
}

fun <T : Throwable> Throwable.hasCauseOfType(clazz: KClass<T>) =
    causalChain().any(clazz::isInstance)

fun <T : Throwable> Throwable.findCauseOfType(clazz: KClass<T>): T? =
    causalChain()
        .filter(clazz::isInstance)
        .map { clazz.java.cast(it) }
        .firstOrNull()
