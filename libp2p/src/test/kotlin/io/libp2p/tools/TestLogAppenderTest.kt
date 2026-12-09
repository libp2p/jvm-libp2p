package io.libp2p.tools

import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.AbstractConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TestLogAppenderTest {

    @Test
    fun `uninstall leaves the logging configuration as it was`() {
        val config = (LogManager.getContext(false) as LoggerContext).configuration
        val appendersBefore = config.appenders.toMap()
        val rootAppendersBefore = config.rootLogger.appenders.toMap()

        val appender = TestLogAppender().install()
        LogManager.getLogger(TestLogAppenderTest::class.java).warn("captured")
        appender.uninstall()

        assertThat(appender.logs).hasSize(1)
        assertThat(config.appenders).isEqualTo(appendersBefore)
        assertThat(config.rootLogger.appenders).isEqualTo(rootAppendersBefore)
    }

    @Test
    fun `overlapping instances each capture events and closing one keeps the other`() {
        val logger = LogManager.getLogger(TestLogAppenderTest::class.java)

        TestLogAppender().install().use { outer ->
            TestLogAppender().install().use { inner ->
                logger.warn("both")
                assertThat(inner.logs.map { it.message.formattedMessage }).containsExactly("both")
            }
            logger.warn("outer only")
            assertThat(outer.logs.map { it.message.formattedMessage }).containsExactly("both", "outer only")
        }
    }

    @Test
    fun `a log call already in flight when the appender is closed does not throw`() {
        val loggerName = "${TestLogAppenderTest::class.java.name}.inFlight"
        val rootLogger = LogManager.getRootLogger() as Logger
        // Added to the root logger before the TestLogAppender, so log4j calls it first: it holds
        // the logging thread after log4j has taken its snapshot of the root logger's appenders.
        val gate = GateAppender(loggerName)
        rootLogger.addAppender(gate)
        gate.start()
        try {
            val appender = TestLogAppender().install()
            val logged = CompletableFuture.runAsync {
                LogManager.getLogger(loggerName).warn("in flight")
            }
            assertThat(gate.entered.await(5, TimeUnit.SECONDS)).isTrue()

            appender.close()
            gate.release.countDown()

            logged.get(5, TimeUnit.SECONDS)
        } finally {
            gate.release.countDown()
            rootLogger.removeAppender(gate)
            (rootLogger.context.configuration as AbstractConfiguration).removeAppender(gate.name)
            gate.stop()
        }
    }

    /** Holds events from [loggerName] until [release] is counted down; lets every other event through. */
    private class GateAppender(private val loggerName: String) :
        AbstractAppender("test-log-appender-gate", null, null, false, null) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun append(event: LogEvent) {
            if (event.loggerName == loggerName) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
    }
}
