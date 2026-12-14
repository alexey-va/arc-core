package ru.arc.velocity.core

import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.scheduler.ScheduledTask as VelocityScheduledTaskHandle
import com.velocitypowered.api.scheduler.Scheduler
import com.velocitypowered.api.scheduler.TaskStatus
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class VelocityTaskSchedulerTest : FreeSpec({

    fun schedulerHarness(): Triple<ProxyServer, Scheduler, VelocityTaskScheduler> {
        val proxyServer = mockk<ProxyServer>()
        val velocityScheduler = mockk<Scheduler>()
        every { proxyServer.scheduler } returns velocityScheduler
        return Triple(proxyServer, velocityScheduler, VelocityTaskScheduler(proxyServer, "proxyarc"))
    }

    "one-shot tasks are untracked after execution" {
        val (proxyServer, velocityScheduler, scheduler) = schedulerHarness()
        val runnableSlot = slot<Runnable>()
        val builder = mockk<Scheduler.TaskBuilder>()
        val handle = mockk<VelocityScheduledTaskHandle>()

        every { velocityScheduler.buildTask("proxyarc", capture(runnableSlot)) } returns builder
        every { builder.schedule() } answers {
            runnableSlot.captured.run()
            handle
        }
        every { handle.status() } returns TaskStatus.FINISHED
        every { handle.cancel() } returns Unit

        val counter = AtomicInteger()
        scheduler.runSync { counter.incrementAndGet() }

        counter.get() shouldBe 1
        scheduler.trackedCount() shouldBe 0
        verify { proxyServer.scheduler }
    }

    "completion on another thread before handle publication releases ticks and subticks" {
        val (server, native) = schedulerHarness()
        val scheduler = VelocitySubtickScheduler(server, "proxyarc")
        val callback = slot<Runnable>()
        val builder = mockk<Scheduler.TaskBuilder>()
        val handle = mockk<VelocityScheduledTaskHandle>()
        every { native.buildTask("proxyarc", capture(callback)) } returns builder
        every { builder.delay(any(), any<TimeUnit>()) } returns builder
        every { builder.schedule() } answers {
            CompletableFuture.runAsync(callback.captured).get(5, TimeUnit.SECONDS)
            handle
        }
        val runs = AtomicInteger()
        scheduler.runSync { runs.incrementAndGet() }
        scheduler.runLater(7.milliseconds) { runs.incrementAndGet() }
        runs.get() shouldBe 2
        scheduler.tickTrackedCount() shouldBe 0
        scheduler.subtickTrackedCount() shouldBe 0
    }

    "cancellation during native registration cancels late handles without running stale callbacks" {
        val (server, native) = schedulerHarness()
        val scheduler = VelocitySubtickScheduler(server, "proxyarc")
        val callback = slot<Runnable>()
        val builder = mockk<Scheduler.TaskBuilder>()
        val handle = mockk<VelocityScheduledTaskHandle>()
        every { native.buildTask("proxyarc", capture(callback)) } returns builder
        every { builder.delay(any(), any<TimeUnit>()) } returns builder
        every { builder.repeat(any(), any<TimeUnit>()) } returns builder
        every { handle.cancel() } returns Unit
        every { builder.schedule() } answers {
            scheduler.cancelAll()
            callback.captured.run()
            handle
        }
        val one = scheduler.runSync { error("cancelled one-shot") }
        val timer = scheduler.runTimer(7.milliseconds, 13.milliseconds) { error("cancelled timer") }
        one.isCancelled shouldBe true
        timer.isCancelled shouldBe true
        scheduler.tickTrackedCount() shouldBe 0
        scheduler.subtickTrackedCount() shouldBe 0
        verify(exactly = 2) { handle.cancel() }
        every { builder.schedule() } throws IllegalStateException("rejected")
        runCatching { scheduler.runAsync {} }.isFailure shouldBe true
        scheduler.tickTrackedCount() shouldBe 0
    }

    "cancelAll invalidates every callback before delegating native cancellation" {
        val (_, native, scheduler) = schedulerHarness()
        val callbacks = mutableListOf<Runnable>()
        val builder = mockk<Scheduler.TaskBuilder>()
        val first = mockk<VelocityScheduledTaskHandle>()
        val second = mockk<VelocityScheduledTaskHandle>()
        every { native.buildTask("proxyarc", capture(callbacks)) } returns builder
        every { builder.schedule() } returnsMany listOf(first, second)
        every { first.cancel() } answers { callbacks.last().run() }
        every { second.cancel() } returns Unit
        scheduler.runSync { error("cancelled first") }
        scheduler.runAsync { error("cancelled second") }
        scheduler.cancelAll()
        scheduler.trackedCount() shouldBe 0
        verify(exactly = 1) { second.cancel() }
    }

    "repeating tasks stay tracked until cancelled" {
        val (proxyServer, velocityScheduler, scheduler) = schedulerHarness()
        val handle = mockk<VelocityScheduledTaskHandle>()
        val builder = mockk<Scheduler.TaskBuilder>()

        every { velocityScheduler.buildTask("proxyarc", any<Runnable>()) } returns builder
        every { builder.delay(any(), any<TimeUnit>()) } returns builder
        every { builder.repeat(any(), any<TimeUnit>()) } returns builder
        every { builder.schedule() } returns handle
        every { handle.status() } returns TaskStatus.SCHEDULED
        every { handle.cancel() } returns Unit

        val task = scheduler.runTimer(0, 20) {}
        scheduler.trackedCount() shouldBe 1
        task.cancel()
        scheduler.trackedCount() shouldBe 0
    }

    "cancelled delayed task is untracked before execution" {
        val (proxyServer, velocityScheduler, scheduler) = schedulerHarness()
        val runnableSlot = slot<Runnable>()
        val builder = mockk<Scheduler.TaskBuilder>()
        val handle = mockk<VelocityScheduledTaskHandle>()

        every { velocityScheduler.buildTask("proxyarc", capture(runnableSlot)) } returns builder
        every { builder.delay(1000L, TimeUnit.MILLISECONDS) } returns builder
        every { builder.schedule() } returns handle
        every { handle.status() } returns TaskStatus.CANCELLED
        every { handle.cancel() } returns Unit

        val task = scheduler.runLater(20) {}
        scheduler.trackedCount() shouldBe 1
        task.cancel()
        scheduler.trackedCount() shouldBe 0

        runnableSlot.captured.run()
    }
})
