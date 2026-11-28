package com.findmycat.app

import android.os.Looper
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** Preserve uncaught diagnostics and turn runtime-thread failures into test failures. */
class RuntimeThreadFailures : TestRule {
    override fun apply(base: Statement, description: Description) = object : Statement() {
        override fun evaluate() {
            val failures = ConcurrentLinkedQueue<Throwable>()
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                failures.add(AssertionError("Uncaught runtime failure on ${thread.name}", error))
                if (previous != null) previous.uncaughtException(thread, error) else error.printStackTrace()
            }
            try {
                try { base.evaluate() } catch (error: Throwable) { failures.add(error) }
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var active: List<Thread>
                do {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
                    active = Thread.getAllStackTraces().keys.filter {
                        it.isAlive && (it.name == "LayerManager" || it.name == "TileDownloadThread")
                    }
                    if (active.isNotEmpty()) Thread.sleep(10)
                } while (active.isNotEmpty() && System.nanoTime() < end)
                if (active.isNotEmpty()) {
                    active.forEach { thread -> System.err.println("${thread.name}: ${thread.stackTrace.joinToString("\n")}") }
                    failures.add(AssertionError("Map runtime threads remain after teardown: ${active.map { it.name }}"))
                }
            } finally { Thread.setDefaultUncaughtExceptionHandler(previous) }
            MultipleFailureException.assertEmpty(failures.toList())
        }
    }
}
