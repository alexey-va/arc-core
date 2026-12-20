package ru.arc.logging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.*
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.config.ConfigurationListener
import org.apache.logging.log4j.core.config.DefaultConfiguration
import pl.tkowalcz.tjahzi.log4j2.LokiAppender
import pl.tkowalcz.tjahzi.log4j2.LokiAppenderBuilder
import ru.arc.config.Config
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class LokiLoggingLifecycleTest : FreeSpec({
    "the final send can occur during stop and must finish before the plugin unloads" {
        val transport = LokiTransport()
        val sent = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val sender = Thread.ofPlatform().daemon().unstarted {
            transport.incrementHttpConnectAttempts()
            transport.incrementSentHttpRequests(32)
            sent.countDown()
            exit.await(10, TimeUnit.SECONDS)
        }
        val appender = mockk<LokiAppender>()
        every { appender.stop() } answers {
            sender.start()
            check(sent.await(5, TimeUnit.SECONDS))
        }
        try {
            val stop = transport.stop(appender, System.nanoTime() + TimeUnit.SECONDS.toNanos(8))
            sent.await(5, TimeUnit.SECONDS) shouldBe true
            shouldThrow<TimeoutException> { stop.get(100, TimeUnit.MILLISECONDS) }
            exit.countDown()
            stop.get(5, TimeUnit.SECONDS) shouldBe Unit
            sender.isAlive shouldBe false
            transport.sentHttpRequests shouldBe 1L
            transport.httpConnectAttempts shouldBe 1L
        } finally {
            exit.countDown()
            sender.join(2000)
        }
    }

    "a connection attempt without a write cannot silently outlive the deadline" {
        val transport = LokiTransport()
        val attempted = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val sender = Thread.ofPlatform().daemon().start {
            transport.incrementHttpConnectAttempts()
            attempted.countDown()
            exit.await(10, TimeUnit.SECONDS)
        }
        try {
            attempted.await(5, TimeUnit.SECONDS) shouldBe true
            val stop = transport.stop(mockk(relaxed = true), System.nanoTime())
            shouldThrow<ExecutionException> { stop.get(3, TimeUnit.SECONDS) }.cause?.message shouldBe
                "Loki transport did not stop before plugin unload"
        } finally {
            exit.countDown()
            sender.join(2000)
        }
    }

    "an appender blocked in stop is cancelled at the shared deadline" {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val appender = mockk<LokiAppender>()
        every { appender.stop() } answers {
            entered.countDown()
            try {
                CountDownLatch(1).await(10, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
            Unit
        }
        val deadline = System.nanoTime()
        val stop = LokiTransport().stop(appender, deadline)
        try {
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            shouldThrow<TimeoutException> { stop.awaitLokiStop(deadline) }
            stop.isCancelled shouldBe true
            interrupted.await(5, TimeUnit.SECONDS) shouldBe true
        } finally {
            stop.cancel(true)
        }
    }

    "close removes exact listener and appender identities across generations without removing a replacement" {
        val directory = Files.createTempDirectory("arc-logging-lifecycle")
        Files.writeString(directory.resolve("logging.yml"), "enabled: true\nlabels:\n  service_name: test\n")
        val configuration = spyk(DefaultConfiguration())
        val listeners = mutableListOf<ConfigurationListener>()
        every { configuration.addListener(capture(listeners)) } answers { callOriginal() }
        val context = mockk<LoggerContext>(relaxed = true) { every { this@mockk.configuration } returns configuration }
        val root = mockk<Logger>(relaxed = true) { every { this@mockk.context } returns context }
        val first = mockk<LokiAppender>(relaxed = true) {
            every { name } returns "LifecycleLoki"
            every { isStarted } returns true
        }
        val second = mockk<LokiAppender>(relaxed = true) {
            every { name } returns "LifecycleLoki"
            every { isStarted } returns true
        }
        val replacement = mockk<LokiAppender>(relaxed = true) { every { name } returns "LifecycleLoki" }
        LokiLogging.close()
        mockkStatic(LogManager::class)
        mockkConstructor(LokiAppenderBuilder::class)
        every { LogManager.getRootLogger() } returns root
        every { anyConstructed<LokiAppenderBuilder<*>>().build() } returnsMany listOf(first, second)
        try {
            val config = Config(directory, "logging.yml")
            LokiLogging.install(config, LokiAttachTarget.ROOT, "ru.arc", "LifecycleLoki") shouldBe true
            configuration.rootLogger.appenders["LifecycleLoki"] shouldBeSameInstanceAs first
            verifyOrder { first.setMonitoringModule(ofType<LokiTransport>()); first.start() }
            val oldListener = listeners.single()
            LokiLogging.close()
            LokiLogging.close()
            configuration.rootLogger.appenders.containsKey("LifecycleLoki") shouldBe false
            configuration.appenders.containsKey("LifecycleLoki") shouldBe false
            verify(exactly = 1) { configuration.removeListener(oldListener); first.stop() }
            oldListener.onChange(mockk())
            listeners.size shouldBe 1
            LokiLogging.reinstallFromState() shouldBe false

            LokiLogging.install(config, LokiAttachTarget.ROOT, "ru.arc", "LifecycleLoki") shouldBe true
            oldListener.onChange(mockk())
            verify(exactly = 2) { context.updateLoggers() }
            configuration.appenders["LifecycleLoki"] = replacement
            configuration.rootLogger.removeAppender("LifecycleLoki")
            configuration.rootLogger.addAppender(replacement, org.apache.logging.log4j.Level.INFO, null)
            configuration.appenders["LifecycleLoki"] shouldBeSameInstanceAs replacement
            LokiLogging.close()
            configuration.appenders["LifecycleLoki"] shouldBeSameInstanceAs replacement
            configuration.rootLogger.appenders["LifecycleLoki"] shouldBeSameInstanceAs replacement
            verify(exactly = 1) { configuration.removeListener(listeners.last()); second.stop() }
            verify(exactly = 0) { replacement.stop() }
        } finally {
            LokiLogging.close()
            unmockkConstructor(LokiAppenderBuilder::class)
            unmockkStatic(LogManager::class)
            directory.toFile().deleteRecursively()
        }
    }
})
