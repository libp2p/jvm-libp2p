package io.libp2p.etc.util

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test

class RunAllTest {

    private val ran = mutableListOf<String>()

    private fun step(name: String, failure: Throwable? = null): () -> Unit = {
        ran += name
        failure?.also { throw it }
    }

    @Test
    fun `runs all steps in order when none throws`() {
        assertThatCode { runAll(step("a"), step("b"), step("c")) }.doesNotThrowAnyException()

        assertThat(ran).containsExactly("a", "b", "c")
    }

    @Test
    fun `runs the steps after one that throws and rethrows its failure`() {
        val failure = RuntimeException("b failed")

        val thrown = catchThrowable { runAll(step("a"), step("b", failure), step("c")) }

        assertThat(thrown).isSameAs(failure).hasNoSuppressedExceptions()
        assertThat(ran).containsExactly("a", "b", "c")
    }

    @Test
    fun `rethrows the first failure with the later ones suppressed in it`() {
        val first = RuntimeException("a failed")
        val second = IllegalStateException("b failed")
        val third = Error("d failed")

        val thrown = catchThrowable { runAll(step("a", first), step("b", second), step("c"), step("d", third)) }

        assertThat(thrown).isSameAs(first)
        assertThat(thrown.suppressed).containsExactly(second, third)
        assertThat(ran).containsExactly("a", "b", "c", "d")
    }

    @Test
    fun `a failure thrown by two steps is rethrown without suppressing itself`() {
        val failure = RuntimeException("failed")

        val thrown = catchThrowable { runAll(step("a", failure), step("b", failure)) }

        assertThat(thrown).isSameAs(failure).hasNoSuppressedExceptions()
    }
}
