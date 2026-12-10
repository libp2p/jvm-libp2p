package io.libp2p.etc.types

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.io.IOException

class OtherExtTest {

    @Test
    fun `finds a cause anywhere in the chain`() {
        val io = IOException("io")
        val chain = RuntimeException("outer", IllegalStateException("middle", io))

        assertThat(chain.hasCauseOfType(IOException::class)).isTrue()
        assertThat(chain.findCauseOfType(IOException::class)).isSameAs(io)
        assertThat(chain.hasCauseOfType(RuntimeException::class)).isTrue()
        assertThat(chain.findCauseOfType(RuntimeException::class)).isSameAs(chain)
        assertThat(chain.hasCauseOfType(UnsupportedOperationException::class)).isFalse()
        assertThat(chain.findCauseOfType(UnsupportedOperationException::class)).isNull()
    }

    @Test
    fun `returns the first matching cause`() {
        val inner = IllegalArgumentException("inner")
        val outer = IllegalStateException("outer", inner)

        assertThat(IOException("top", outer).findCauseOfType(RuntimeException::class)).isSameAs(outer)
    }

    @Test
    fun `handles a cause loop`() {
        // initCause allows a loop that the constructors cannot build: a.cause = b, b.cause = a.
        val io = IOException("io")
        val a = RuntimeException("a")
        val b = IllegalStateException("b")
        a.initCause(b)
        b.initCause(a)
        val withIo = RuntimeException("top", io)
        io.initCause(a)

        assertThat(noThrow { a.hasCauseOfType(IllegalStateException::class) }).isTrue()
        assertThat(noThrow { a.findCauseOfType(IllegalStateException::class) }).isSameAs(b)
        assertThat(noThrow { a.hasCauseOfType(IOException::class) }).isFalse()
        assertThat(noThrow { a.findCauseOfType(IOException::class) }).isNull()
        assertThat(noThrow { withIo.findCauseOfType(IOException::class) }).isSameAs(io)
        assertThat(noThrow { withIo.hasCauseOfType(UnsupportedOperationException::class) }).isFalse()
    }

    @Test
    fun `causal chain can be iterated more than once`() {
        val a = RuntimeException("a")
        val b = IllegalStateException("b")
        a.initCause(b)
        b.initCause(a)
        val chain = noThrow { a.causalChain() }

        assertThat(noThrow { chain.toList() }).containsExactly(a, b)
        assertThat(noThrow { chain.toList() }).containsExactly(a, b)
    }

    // An exception thrown here may reference the cause loop, which hangs Gradle's test failure
    // reporting, so fail with its description only.
    private fun <T> noThrow(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            fail<T>("Threw $e")
        }
}
