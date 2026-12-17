package io.libp2p.etc.util

/**
 * Runs all [steps] in order, each one even if an earlier one throws. Once they have all run, the
 * first failure is rethrown with any later ones added to it as suppressed, so that none is lost.
 */
internal fun runAll(vararg steps: () -> Unit) {
    var first: Throwable? = null
    for (step in steps) {
        try {
            step()
        } catch (e: Throwable) {
            val earlier = first
            when {
                earlier == null -> first = e
                // a Throwable can't suppress itself
                earlier !== e -> earlier.addSuppressed(e)
            }
        }
    }
    first?.also { throw it }
}
