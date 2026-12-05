package ru.arc.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BudgetedTaskQueueTest : FunSpec({
    test("a pending future yields its budget to ready work and resumes on the owner after a worker completion") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope, maximumSteps = 3, nanoTime = { 0 })
        val gate = CompletableFuture<Unit>()
        val owner = Thread.currentThread()
        var steps = 0
        val waiting = queue.submit({ true }) {
            check(Thread.currentThread() === owner)
            steps++
            queue.await(gate)
        }
        var ready = 0
        queue.submit({ true }) { ++ready == 4 }
        scheduler.tick()
        steps shouldBe 1
        ready shouldBe 2
        scheduler.tick(10)
        steps shouldBe 1
        ready shouldBe 4
        scheduler.pendingCount() shouldBe 0
        CompletableFuture.runAsync { gate.complete(Unit) }.get(5, TimeUnit.SECONDS)
        steps shouldBe 1
        scheduler.tick(2)
        waiting.get(1, TimeUnit.SECONDS) shouldBe Unit
        steps shouldBe 2
        scheduler.pendingCount() shouldBe 0
        queue.close()
        scope.close()
    }

    test("failed waits spend the budget in order and stale context wins before the load failure") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope, maximumSteps = 1, nanoTime = { 0 })
        val staleGate = CompletableFuture<Unit>()
        val failedGate = CompletableFuture<Unit>()
        val cancelledGate = CompletableFuture<Unit>()
        val closedGate = CompletableFuture<Unit>()
        var current = true
        var mutations = 0
        var failedSteps = 0
        val stale = queue.submit({ current }) {
            if (!queue.await(staleGate)) return@submit false
            mutations++
            true
        }
        val failed = queue.submit({ true }) { failedSteps++; queue.await(failedGate) }
        val cancelled = queue.submit({ true }) { queue.await(cancelledGate) }
        val closed = queue.submit({ true }) { queue.await(closedGate) }
        scheduler.tick(4)
        current = false
        val failure = IllegalStateException("chunk load failed")
        staleGate.completeExceptionally(failure)
        failedGate.completeExceptionally(failure)
        stale.isDone shouldBe false
        failed.isDone shouldBe false
        cancelled.cancel(false) shouldBe true
        cancelledGate.numberOfDependents shouldBe 0
        cancelledGate.isDone shouldBe false
        scheduler.tick()
        stale.isCancelled shouldBe true
        failed.isDone shouldBe false
        scheduler.tick()
        failed.handle { _, cause -> cause }.get(1, TimeUnit.SECONDS) shouldBe failure
        failedSteps shouldBe 1
        queue.close()
        closed.isCancelled shouldBe true
        closedGate.numberOfDependents shouldBe 0
        closedGate.isDone shouldBe false
        closedGate.complete(Unit)
        scheduler.pendingCount() shouldBe 0
        mutations shouldBe 0
        scope.close()
    }

    test("a ready future and a completion racing with parking spend only the current tick allowance") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope, maximumSteps = 2, nanoTime = { 0 })
        val gate = CompletableFuture<Unit>()
        val ready = queue.submit({ true }) { queue.await(CompletableFuture.completedFuture(Unit)) }
        var steps = 0
        val raced = queue.submit({ true }) {
            steps++
            queue.await(gate).also { gate.complete(Unit) }
        }
        var tick = 0L
        queue.drainAvailable { tick }
        ready.isDone shouldBe true
        steps shouldBe 1
        queue.drainAvailable { tick }
        raced.isDone shouldBe false
        tick++
        scheduler.tick()
        raced.get(1, TimeUnit.SECONDS) shouldBe Unit
        steps shouldBe 2
        queue.close()
        scope.close()
    }

    test("explicit pumps and scheduled callbacks share one allowance for the authoritative tick") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        var tick = 10L
        val queue = BudgetedTaskQueue(scope, maximumSteps = 8, nanoTime = { 0 })
        var first = 0
        var second = 0
        val a = queue.submit({ true }) { ++first == 10 }
        val b = queue.submit({ true }) { ++second == 10 }
        first + second shouldBe 0
        queue.drainAvailable { tick }
        first shouldBe 4; second shouldBe 4
        queue.drainAvailable { tick }
        scheduler.tick() // Even a scheduled drain cannot reset this platform tick's allowance.
        first + second shouldBe 8
        tick++
        queue.drainAvailable { tick }
        first + second shouldBe 16
        tick++
        scheduler.tick()
        a.isDone shouldBe true; b.isDone shouldBe true
        queue.close(); scope.close()
    }

    test("explicit pumps retain time spent by earlier pumps in the same tick") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        var tick = 0L
        var nanos = 0L
        val queue = BudgetedTaskQueue(scope, maximumNanos = 2_000_000L, nanoTime = { nanos })
        var calls = 0
        queue.submit({ true }) { calls++; nanos += 1_000_000; false }
        queue.drainAvailable { tick }
        queue.drainAvailable { tick }
        calls shouldBe 2
        tick++
        scheduler.tick()
        calls shouldBe 4
        queue.close(); scope.close()
    }
    test("one count budget is shared fairly by simultaneous operations") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope, maximumSteps = 128, nanoTime = { 0 })
        val counts = IntArray(100)
        val results = counts.indices.map { index -> queue.submit({ true }) { ++counts[index] == 3 } }
        counts.sum() shouldBe 0
        scheduler.tick()
        counts.sum() shouldBe 128
        counts.min() shouldBe 1
        counts.max() shouldBe 2
        scheduler.tick(2)
        counts.sum() shouldBe 300
        results.all { it.isDone && !it.isCompletedExceptionally } shouldBe true
        queue.close()
        scope.close()
    }

    test("time exhaustion yields and stale or closed work cannot mutate again") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        var nanos = 0L
        val queue = BudgetedTaskQueue(scope, nanoTime = { nanos })
        var current = true
        var calls = 0
        val result = queue.submit({ current }) { nanos += 1_000_000; calls++; false }
        scheduler.tick()
        calls shouldBe 4
        result.isDone shouldBe false
        current = false
        scheduler.tick()
        result.isCompletedExceptionally shouldBe true
        val abandoned = queue.submit({ true }) { calls++; false }
        queue.close()
        scheduler.tick()
        abandoned.isCompletedExceptionally shouldBe true
        calls shouldBe 4
        scope.close()
    }

    test("burst beyond the old admission limit finishes every task within the default tick budget") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope, nanoTime = { 0 })
        val counts = IntArray(10_000)
        val results = counts.indices.map { index -> queue.submit({ true }) { counts[index]++; true } }
        counts.sum() shouldBe 0
        results.none { it.isDone } shouldBe true
        repeat(20) { tick ->
            scheduler.tick()
            counts.sum() shouldBe minOf((tick + 1) * 512, counts.size)
        }
        counts.all { it == 1 } shouldBe true
        results.all { it.isDone && !it.isCompletedExceptionally } shouldBe true
        queue.close(); scope.close()
    }

    test("allocation hint does not reject work and failed steps do not strand siblings") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope, maximumPending = 2)
        val failed = queue.submit({ true }) { error("failed native step") }
        var calls = 0
        val healthy = queue.submit({ true }) { calls++; true }
        val overflow = queue.submit({ true }) { calls++; true }
        overflow.isDone shouldBe false
        calls shouldBe 0
        scheduler.tick()
        failed.isCompletedExceptionally shouldBe true
        healthy.isCompletedExceptionally shouldBe false
        healthy.isDone shouldBe true
        overflow.isDone shouldBe true
        overflow.isCompletedExceptionally shouldBe false
        calls shouldBe 2
        queue.close()
        scope.close()
    }

    test("close from inside a native step cancels its unfinished future") {
        val scheduler = TestTaskScheduler()
        val scope = LifecycleTaskScope(scheduler)
        val queue = BudgetedTaskQueue(scope)
        val pending = queue.submit({ true }) { queue.close(); false }
        scheduler.tick()
        pending.isCompletedExceptionally shouldBe true
        scope.close()
    }
})
