package io.screenstream.shared.logging

import io.screenstream.shared.logging.Logger.Level
import org.junit.Assert.assertEquals
import org.junit.Test

class LoggerTest {
    private data class LogEntry(val level: Level, val tag: String, val message: String, val cause: Throwable?)

    private val recordedEntries = mutableListOf<LogEntry>()
    private val logger = object : Logger {
        override fun log(level: Level, tag: String, msg: String, cause: Throwable?) {
            recordedEntries += LogEntry(level, tag, msg, cause)
        }
    }

    @Test
    fun eachShortcutLogsOnceAtItsLevelWithDefaultArguments() {
        logger.v()
        logger.d()
        logger.i()
        logger.w()
        logger.e()

        assertEquals(expectedLevels.map { LogEntry(it, "", "Invoked", null) }, recordedEntries)
    }

    @Test
    fun eachShortcutForwardsTagMessageAndCauseOnceAtItsLevel() {
        val cause = IllegalStateException("failure")
        logger.v("tag", "message", cause)
        logger.d("tag", "message", cause)
        logger.i("tag", "message", cause)
        logger.w("tag", "message", cause)
        logger.e("tag", "message", cause)

        assertEquals(expectedLevels.map { LogEntry(it, "tag", "message", cause) }, recordedEntries)
    }

    private companion object {
        private val expectedLevels = listOf(Level.Verbose, Level.Debug, Level.Info, Level.Warn, Level.Error)
    }
}
