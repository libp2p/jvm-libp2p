package io.libp2p.tools

import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.AbstractConfiguration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

// log4j matches appenders by name, so each instance gets its own: a second instance with the same
// name would not be attached to the root logger while the first is, and uninstalling either would
// detach both.
// ignoreExceptions = true: log4j snapshots the root logger's appenders before calling them, so a
// thread that is already logging can still reach this appender after uninstall() stopped it. log4j
// then reports the stopped appender to its status logger and, unless exceptions are ignored, throws
// into that thread's log call (e.g. on a Netty event loop, aborting the handler that was logging).
class TestLogAppender :
    AbstractAppender("test-" + nextId.incrementAndGet(), null, null, true, null),
    AutoCloseable {
    // Appended from whichever thread logs (e.g. Netty event loops) while tests read it.
    val logs: MutableList<LogEvent> = CopyOnWriteArrayList()

    fun install(): TestLogAppender {
        // Started before it is attached: log4j drops an event that reaches a non-started appender.
        start()
        (LogManager.getRootLogger() as Logger).addAppender(this)
        return this
    }

    fun uninstall() {
        val rootLogger = LogManager.getRootLogger() as Logger
        rootLogger.removeAppender(this)
        // Logger.addAppender also registered this appender by name in the configuration's appender
        // map, where it would otherwise stay (with its events) for the rest of the JVM. Remove it
        // only if that entry is this appender, so a configured appender of the same name is kept.
        val config = rootLogger.context.configuration
        if (config.appenders[name] === this && config is AbstractConfiguration) {
            config.removeAppender(name)
        }
        stop()
    }

    override fun close() {
        uninstall()
    }

    fun hasAny(level: Level) = logs.any { it.level == level }
    fun hasAnyWarns() = hasAny(Level.ERROR) || hasAny(Level.WARN)

    override fun append(event: LogEvent) {
        logs += event.toImmutable()
    }

    private companion object {
        val nextId = AtomicLong()
    }
}
