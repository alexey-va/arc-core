package ru.arc.velocity.core

import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.scheduler.ScheduledTask as VelocityScheduledTaskHandle
import com.velocitypowered.api.scheduler.TaskStatus
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import ru.arc.core.TickConstants
import java.util.concurrent.TimeUnit

/** Velocity may start or complete a callback before its native schedule() returns. */
class VelocityTaskScheduler(
    private val server: ProxyServer,
    private val plugin: Any,
) : TaskScheduler {
    private val tasks = linkedSetOf<Adapter>()
    private var nextId = 0

    override fun runAsync(task: Runnable): ScheduledTask = runSync(task)

    override fun runSync(task: Runnable): ScheduledTask = scheduleMillis(null, null, task)

    override fun runLater(delayTicks: Long, task: Runnable): ScheduledTask =
        scheduleMillis(delayTicks * TickConstants.TICK_MS, null, task)

    override fun runLaterAsync(delayTicks: Long, task: Runnable): ScheduledTask = runLater(delayTicks, task)

    override fun runTimer(delayTicks: Long, periodTicks: Long, task: Runnable): ScheduledTask =
        scheduleMillis(delayTicks * TickConstants.TICK_MS, periodTicks * TickConstants.TICK_MS, task)

    override fun runTimerAsync(delayTicks: Long, periodTicks: Long, task: Runnable): ScheduledTask =
        runTimer(delayTicks, periodTicks, task)

    override fun cancelAll() {
        // Invalidate all callbacks before native cancellation can reenter this scheduler.
        val pending = synchronized(tasks) { tasks.mapNotNull { it.markCancelled() }.also { tasks.clear() } }
        pending.forEach { it.cancel() }
    }

    internal fun trackedCount(): Int = synchronized(tasks) { tasks.size }
    internal fun trackedCount(subtick: Boolean): Int = synchronized(tasks) { tasks.count { it.subtick == subtick } }

    internal fun scheduleMillis(delay: Long?, period: Long?, task: Runnable, subtick: Boolean = false): ScheduledTask {
        // Register first. No native scheduler call or user code runs while holding the registry lock.
        val adapter = synchronized(tasks) { Adapter(++nextId, subtick).also(tasks::add) }
        val wrapped = Runnable {
            if (adapter.cancelled) return@Runnable
            try {
                task.run()
            } finally {
                if (period == null) synchronized(tasks) { tasks.remove(adapter) }
            }
        }
        try {
            var builder = server.scheduler.buildTask(plugin, wrapped)
            if (delay != null) builder = builder.delay(delay, TimeUnit.MILLISECONDS)
            if (period != null) builder = builder.repeat(period, TimeUnit.MILLISECONDS)
            adapter.attach(builder.schedule())
        } catch (failure: Throwable) {
            synchronized(tasks) { tasks.remove(adapter) }
            throw failure
        }
        return adapter
    }

    private inner class Adapter(override val id: Int, val subtick: Boolean) : ScheduledTask {
        @Volatile var cancelled = false
            private set
        private var delegate: VelocityScheduledTaskHandle? = null

        fun attach(handle: VelocityScheduledTaskHandle) {
            val cancelNow = synchronized(tasks) {
                delegate = handle
                cancelled
            }
            if (cancelNow) handle.cancel()
        }

        override val isCancelled: Boolean
            get() = cancelled || delegate?.status() == TaskStatus.CANCELLED

        /** Called under the registry lock. A handle published later is cancelled by attach(). */
        fun markCancelled(): VelocityScheduledTaskHandle? {
            if (cancelled) return null
            cancelled = true
            return delegate
        }

        override fun cancel() {
            val handle = synchronized(tasks) {
                tasks.remove(this)
                markCancelled()
            }
            handle?.cancel()
        }
    }
}
