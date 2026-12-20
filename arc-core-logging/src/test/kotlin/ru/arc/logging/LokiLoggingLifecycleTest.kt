package ru.arc.logging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.*
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AsyncAppender
import org.apache.logging.log4j.core.config.ConfigurationListener
import org.apache.logging.log4j.core.config.DefaultConfiguration
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.SimpleMessage
import pl.tkowalcz.tjahzi.log4j2.LokiAppender
import pl.tkowalcz.tjahzi.log4j2.LokiAppenderBuilder
import ru.arc.config.Config
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class LokiLoggingLifecycleTest : FreeSpec({
    "the final send can occur during stop and must finish before the plugin unloads" {
        val transport = LokiTransport(mockk(relaxed = true), mockk(relaxed = true))
        val sent = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val sender = Thread.ofPlatform().daemon().unstarted {
            transport.incrementHttpConnectAttempts()
            transport.incrementSentHttpRequests(32)
            sent.countDown()
            exit.await(10, TimeUnit.SECONDS)
        }
        every { transport.sink.stop() } answers {
            sender.start()
            check(sent.await(5, TimeUnit.SECONDS))
        }
        try {
            val stop = transport.stop(System.nanoTime() + TimeUnit.SECONDS.toNanos(8))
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
        val transport = LokiTransport(mockk(relaxed = true), mockk(relaxed = true))
        val attempted = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val sender = Thread.ofPlatform().daemon().start {
            transport.incrementHttpConnectAttempts()
            attempted.countDown()
            exit.await(10, TimeUnit.SECONDS)
        }
        try {
            attempted.await(5, TimeUnit.SECONDS) shouldBe true
            val stop = transport.stop(System.nanoTime())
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
        val appender = mockk<LokiAppender>(relaxed = true)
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
        val stop = LokiTransport(appender, mockk(relaxed = true)).stop(deadline)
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
            every { name } returns "LifecycleLoki-Transport"
            every { isStarted } returns true
        }
        val second = mockk<LokiAppender>(relaxed = true) {
            every { name } returns "LifecycleLoki-Transport"
            every { isStarted } returns true
        }
        val replacement = mockk<LokiAppender>(relaxed = true) { every { name } returns "LifecycleLoki" }
        LokiLogging.close()
        mockkStatic(LogManager::class)
        mockkConstructor(LokiAppenderBuilder::class)
        every { LogManager.getRootLogger() } returns root
        val builders = mutableListOf<Thread>()
        every { anyConstructed<LokiAppenderBuilder<*>>().build() } answers {
            builders += Thread.currentThread()
            if (builders.size == 1) first else second
        }
        try {
            val config = Config(directory, "logging.yml")
            val producer = Thread.currentThread()
            LokiLogging.install(config, LokiAttachTarget.ROOT, "ru.arc", "LifecycleLoki") shouldBe true
            val builder = builders.single()
            (builder === producer) shouldBe false
            builder.join(2000)
            builder.isAlive shouldBe false
            val queue = configuration.rootLogger.appenders["LifecycleLoki"] as AsyncAppender
            LokiLogging.reinstallFromState() shouldBe true
            configuration.rootLogger.appenders["LifecycleLoki"] shouldBeSameInstanceAs queue
            builders.size shouldBe 1
            configuration.appenders["LifecycleLoki-Transport"] shouldBeSameInstanceAs first
            queue.isBlocking shouldBe false
            queue.queueCapacity shouldBe 4096
            verifyOrder { first.setMonitoringModule(ofType<LokiTransport>()); first.start() }
            val oldListener = listeners.single()
            val sent = CompletableFuture<Pair<Thread, LogEvent>>()
            every { first.append(any()) } answers {
                sent.complete(Thread.currentThread() to firstArg<LogEvent>().toImmutable())
                Unit
            }
            queue.append(
                Log4jLogEvent.newBuilder()
                    .setLoggerName("ru.arc")
                    .setThreadName(producer.name)
                    .setLevel(Level.INFO)
                    .setMessage(SimpleMessage("final signal"))
                    .build(),
            )
            LokiLogging.close()
            LokiLogging.close()
            val (worker, event) = sent.get(1, TimeUnit.SECONDS)
            event.message.formattedMessage shouldBe "final signal"
            event.threadName shouldBe producer.name
            event.loggerName shouldBe "ru.arc"
            (worker === producer) shouldBe false
            worker.isAlive shouldBe false
            queue.isStopped shouldBe true
            configuration.appenders.containsKey("LifecycleLoki-Transport") shouldBe false
            configuration.rootLogger.appenders.containsKey("LifecycleLoki") shouldBe false
            configuration.appenders.containsKey("LifecycleLoki") shouldBe false
            verify(exactly = 1) { configuration.removeListener(oldListener); first.stop() }
            oldListener.onChange(mockk())
            listeners.size shouldBe 1
            LokiLogging.reinstallFromState() shouldBe false

            LokiLogging.install(config, LokiAttachTarget.ROOT, "ru.arc", "LifecycleLoki") shouldBe true
            oldListener.onChange(mockk())
            verify(exactly = 3) { context.updateLoggers() }
            configuration.appenders["LifecycleLoki"] = replacement
            configuration.rootLogger.removeAppender("LifecycleLoki")
            configuration.rootLogger.addAppender(replacement, Level.INFO, null)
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
