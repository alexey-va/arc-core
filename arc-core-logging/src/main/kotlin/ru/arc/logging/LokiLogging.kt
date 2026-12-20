package ru.arc.logging

import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.appender.AsyncAppender
import org.apache.logging.log4j.core.config.AppenderRef
import org.apache.logging.log4j.core.config.Configuration
import org.apache.logging.log4j.core.config.ConfigurationListener
import org.apache.logging.log4j.core.filter.BurstFilter
import org.apache.logging.log4j.core.layout.PatternLayout
import pl.tkowalcz.tjahzi.log4j2.LokiAppender
import pl.tkowalcz.tjahzi.log4j2.labels.Label
import pl.tkowalcz.tjahzi.log4j2.labels.StructuredMetadata
import pl.tkowalcz.tjahzi.stats.StandardMonitoringModule
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Installs Tjahzi Loki appender from `logging.yml` (shared by ARC Paper and ProxyARC).
 *
 * Config keys: `enabled`, `host`, `port`, `labels`, `rate`, `maxBurst`, `loki-level`, `loki-format`.
 *
 * Velocity (and any host that reconfigures Log4j2 at runtime) re-attaches the appender on
 * [ConfigurationListener.onChange] so pushes do not stop after a few minutes.
 */
object LokiLogging {
    private val log = LogManager.getLogger(LokiLogging::class.java)

    /** When true, [install] is a no-op (tests). */
    @JvmField
    var disabled: Boolean = false

    const val DEFAULT_LOGGER_PREFIX = "ru.arc"
    const val DEFAULT_CONFIG_FILE = LoggingModuleConfig.RESOURCE

    private data class InstallState(
        val config: Config,
        val target: LokiAttachTarget,
        val loggerPrefix: String,
        val appenderName: String,
    )

    @Volatile
    private var installState: InstallState? = null

    private val reconfigurationListeners = IdentityHashMap<Configuration, ConfigurationListener>()
    private val ownedAppenders = IdentityHashMap<Configuration, MutableMap<String, LokiTransport>>()
    private val stopBudgetNanos = TimeUnit.SECONDS.toNanos(10)
    private var generation = 0L

    @JvmStatic
    fun loadConfig(folder: Path, configFile: String = DEFAULT_CONFIG_FILE): Config =
        ConfigManager.ofModule(folder, configFile)

    @JvmStatic
    @JvmOverloads
    fun install(
        folder: Path,
        configFile: String = DEFAULT_CONFIG_FILE,
        target: LokiAttachTarget = LokiAttachTarget.LOGGER_PREFIX,
        loggerPrefix: String = DEFAULT_LOGGER_PREFIX,
        appenderName: String = "ArcLokiAppender",
    ): Boolean = install(loadConfig(folder, configFile), target, loggerPrefix, appenderName)

    /**
     * @return true if appender was installed, false if skipped (disabled / already off).
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun install(
        config: Config,
        target: LokiAttachTarget = LokiAttachTarget.LOGGER_PREFIX,
        loggerPrefix: String = DEFAULT_LOGGER_PREFIX,
        appenderName: String = "ArcLokiAppender",
    ): Boolean {
        if (disabled) return false
        val module = LoggingModuleConfig(config)
        if (!module.enabled) {
            log.debug("Loki appender disabled in config (enabled=false)")
            close()
            return false
        }

        installState = InstallState(config, target, loggerPrefix, appenderName)
        return attachAppender(module, target, loggerPrefix, appenderName)
    }

    /** Re-apply last install (e.g. ProxyARC `/proxyarc reload` after logging.yml change). */
    @JvmStatic
    @Synchronized
    fun reinstallFromState(): Boolean {
        val state = installState ?: return false
        return install(state.config, state.target, state.loggerPrefix, state.appenderName)
    }

    /**
     * Detach only this generation. Complete the transport shutdown before the host closes the JAR.
     * All configurations share one deadline, including an unresponsive Log4j appender.
     */
    @JvmStatic
    @Synchronized
    fun close() {
        generation++
        installState = null // A reconfiguration callback already queued cannot reinstall us.
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (problem: Throwable) {
                if (failure == null) failure = problem else if (failure !== problem) failure!!.addSuppressed(problem)
            }
        }
        reconfigurationListeners.forEach { (configuration, listener) -> attempt { configuration.removeListener(listener) } }
        reconfigurationListeners.clear()
        val deadline = System.nanoTime() + stopBudgetNanos
        val stops = mutableListOf<FutureTask<Unit>>()
        ownedAppenders.forEach { (configuration, appenders) ->
            appenders.values.forEach { transport ->
                val appender = transport.queue
                (configuration.loggers.values + configuration.rootLogger).forEach { logger ->
                    attempt { if (logger.appenders[appender.name] === appender) logger.removeAppender(appender.name) }
                }
                attempt { configuration.appenders.remove(appender.name, appender) }
                attempt { configuration.appenders.remove(transport.sink.name, transport.sink) }
                attempt { stops += transport.stop(deadline) }
            }
        }
        ownedAppenders.clear()
        for (stop in stops) attempt { stop.awaitLokiStop(deadline) }
        failure?.let { throw IllegalStateException("Could not detach every Loki logging resource", it) }
    }

    @JvmStatic
    fun buildLayout(
        config: Config,
        configuration: Configuration,
    ): org.apache.logging.log4j.core.Layout<String> = buildLayout(LoggingModuleConfig(config), configuration)

    @JvmStatic
    fun buildLayout(
        module: LoggingModuleConfig,
        configuration: Configuration,
    ): org.apache.logging.log4j.core.Layout<String> {
        if (module.lokiFormat == "pattern") {
            return PatternLayout
                .newBuilder()
                .withPattern(
                    "{\"instant\":{\"epochSecond\":%d{UNIX},\"nanoOfSecond\":%nano},"
                        + "\"thread\":\"%t\","
                        + "\"level\":\"%p\","
                        + "\"loggerName\":\"%c\","
                        + "\"message\":\"%enc{%m}{JSON}\","
                        + "\"endOfBatch\":false,"
                        + "\"loggerFqcn\":\"%fqcn\","
                        + "\"threadId\":%tid,"
                        + "\"threadPriority\":%threadPriority}%n",
                )
                .withCharset(StandardCharsets.UTF_8)
                .build()
        }

        return ArcJsonLayout.create(configuration)
    }

    @JvmStatic
    fun resolveLokiLevel(config: Config): Level = LoggingModuleConfig(config).lokiLevel.toLog4j()

    private fun registerReconfigurationListener(configuration: Configuration) {
        if (configuration in reconfigurationListeners) return
        val listenerGeneration = generation
        val listener = ConfigurationListener {
            synchronized(this) {
                if (generation != listenerGeneration) return@ConfigurationListener
                val state = installState ?: return@ConfigurationListener
                val module = LoggingModuleConfig(state.config)
                if (!module.enabled) return@ConfigurationListener
                attachAppender(module, state.target, state.loggerPrefix, state.appenderName)
                registerReconfigurationListener(
                    (LogManager.getRootLogger() as Logger).context.configuration,
                )
            }
        }
        configuration.addListener(listener)
        reconfigurationListeners[configuration] = listener
    }

    private fun attachAppender(
        module: LoggingModuleConfig,
        target: LokiAttachTarget,
        loggerPrefix: String,
        appenderName: String,
    ): Boolean {
        return try {
            val rootLogger = LogManager.getRootLogger() as Logger
            val configuration = rootLogger.context.configuration
            registerReconfigurationListener(configuration)
            val lokiLevel = module.lokiLevel.toLog4j()
            val routes = ownedAppenders.getOrPut(configuration) { mutableMapOf() }
            val route = routes.getOrPut(appenderName) {
                createTransport(module, configuration, appenderName)
            }
            val appender = route.queue
            check(
                configuration.appenders[appenderName] === appender &&
                    configuration.appenders[route.sink.name] === route.sink &&
                    appender.isStarted && route.sink.isStarted,
            ) { "Loki appender was stopped or replaced" }

            when (target) {
                LokiAttachTarget.LOGGER_PREFIX -> {
                    val loggerConfig = configuration.getLoggerConfig(loggerPrefix)
                    if (!loggerConfig.appenderRefs.any { it.ref == appenderName }) {
                        loggerConfig.addAppender(appender, lokiLevel, null)
                    }
                    loggerConfig.level = lokiLevel
                    loggerConfig.isAdditive = false
                }
                LokiAttachTarget.ROOT -> {
                    val loggerConfig = configuration.getLoggerConfig(LogManager.ROOT_LOGGER_NAME)
                    if (!loggerConfig.appenderRefs.any { it.ref == appenderName }) {
                        loggerConfig.addAppender(appender, lokiLevel, null)
                    }
                }
            }

            rootLogger.context.updateLoggers()
            log.info(
                "Loki appender '{}' → {}:{} (target={}, level={})",
                appenderName,
                module.host,
                module.port,
                target,
                lokiLevel,
            )
            true
        } catch (e: Throwable) {
            log.warn("Failed to install Loki appender", e)
            false
        }
    }

    private fun createTransport(
        module: LoggingModuleConfig,
        configuration: Configuration,
        appenderName: String,
    ): LokiTransport {
        val sinkName = "$appenderName-Transport"
        check(appenderName !in configuration.appenders && sinkName !in configuration.appenders) {
            "Loki appender name already in use"
        }
        // Tjahzi caches its encoder and the entire ring buffer in a ThreadLocal on every
        // logging thread. Keep it on a Log4j dispatcher that retires with this generation.
        val queue = AsyncAppender.newBuilder()
            .setName(appenderName)
            .setConfiguration(configuration)
            .setAppenderRefs(arrayOf(AppenderRef.createAppenderRef(sinkName, null, null)))
            .setBufferSize(4096)
            .setBlocking(false)
            .setFilter(
                BurstFilter.newBuilder()
                    .setLevel(module.lokiLevel.toLog4j())
                    .setRate(module.rate.toFloat())
                    .setMaxBurst(module.maxBurst.toLong())
                    .build(),
            )
            .build()
        val builder = LokiAppender.newBuilder()
            .apply {
                host = module.host
                port = module.port
                setLabels(parseLabels(module.labels))
                setHeaders(emptyArray())
                setMetadata(emptyArray<StructuredMetadata>())
                name = sinkName
                setLayout(buildLayout(module, configuration))
            }
        // Netty touches its own thread-local allocator during build, before the first log event.
        // Confine that cache to this one setup call as well. Keep Log4j registration on the caller.
        val sink = CompletableFuture.supplyAsync(builder::build) { task ->
            Thread.ofVirtual().name("arc-loki-build").start(task)
        }.join()
        val route = LokiTransport(sink, queue)
        try {
            sink.setMonitoringModule(route)
            sink.start()
            configuration.addAppender(sink)
            check(sink.isStarted && configuration.appenders[sinkName] === sink) { "Loki transport unavailable" }
            queue.start()
            configuration.addAppender(queue)
            check(queue.isStarted && configuration.appenders[appenderName] === queue) { "Loki queue unavailable" }
            return route
        } catch (failure: Throwable) {
            configuration.appenders.remove(queue.name, queue)
            configuration.appenders.remove(sink.name, sink)
            val deadline = System.nanoTime() + stopBudgetNanos
            runCatching { route.stop(deadline).awaitLokiStop(deadline) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun parseLabels(labels: Map<String, String>): Array<Label> =
        labels
            .entries
            .filter { (key, value) ->
                when {
                    !Label.hasValidName(key) -> {
                        log.warn("Invalid Loki label name: {}", key)
                        false
                    }
                    value.isBlank() -> {
                        log.warn("Blank value for Loki label: {}", key)
                        false
                    }
                    else -> true
                }
            }.map { (key, value) -> Label.createLabel(key, value, null) }
            .toTypedArray()
}

/**
 * Tjahzi 0.9.43 sends requests on one event loop per appender. When the HTTP response
 * consumes its stop budget, stop() can still return before that loop has terminated.
 * Keep the standard counters and record the actual sender, even for the final batch.
 */
internal class LokiTransport(val sink: LokiAppender, val queue: AsyncAppender) : StandardMonitoringModule() {
    @Volatile private var sender: Thread? = null

    override fun incrementSentHttpRequests(bytes: Int) {
        sender = Thread.currentThread()
        super.incrementSentHttpRequests(bytes)
    }

    override fun incrementHttpConnectAttempts() {
        sender = Thread.currentThread()
        super.incrementHttpConnectAttempts()
    }

    fun stop(deadline: Long): FutureTask<Unit> {
        val stop = FutureTask<Unit> {
            try {
                if (queue.isStarted) queue.stop()
            } finally {
                if (!sink.isStopped) sink.stop()
            }
            val worker = sender
            if (worker != null && worker.isAlive) {
                check(worker.join(Duration.ofNanos(deadline - System.nanoTime()))) {
                    "Loki transport did not stop before plugin unload"
                }
            }
        }
        // Tjahzi can retry its own join indefinitely. The host enforces the deadline independently.
        Thread.ofVirtual().name("arc-loki-stop").start(stop)
        return stop
    }
}

/** Do not give each appender a fresh timeout. Keep interruption visible to the host. */
internal fun FutureTask<Unit>.awaitLokiStop(deadline: Long) {
    try {
        get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw interrupted
    } finally {
        if (!isDone) cancel(true)
    }
}
