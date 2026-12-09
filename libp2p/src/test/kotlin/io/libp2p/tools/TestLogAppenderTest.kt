package io.libp2p.tools

import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LoggerContext
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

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
}
