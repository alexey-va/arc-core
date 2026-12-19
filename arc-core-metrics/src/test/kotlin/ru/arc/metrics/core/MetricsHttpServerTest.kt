package ru.arc.metrics.core

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import ru.arc.config.Config
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MetricsHttpServerTest :
    FreeSpec({
        "serves fresh UTF-8 bytes without materializing a scrape string and stops its worker" {
            val registry =
                object : PrometheusMeterRegistry(PrometheusConfig.DEFAULT) {
                    override fun scrape(): String = error("The HTTP server must use the byte stream overload")
                }
            val gauges = CachedGaugeStore(registry)
            withServer(registry) { request ->
                for (value in listOf(7.0, 9.0)) {
                    gauges.applySnapshot("test", listOf(MetricPoint("arc_test_value", "Проверка", value)))
                    val response = request("/metrics", "GET")
                    response.statusCode() shouldBe 200
                    response.headers().firstValueAsLong("Content-Length").asLong shouldBe response.body().size.toLong()
                    response.headers().firstValue("Content-Type").get() shouldBe "text/plain; version=0.0.4; charset=utf-8"
                    response.headers().firstValue("Cache-Control").get() shouldBe "no-store"
                    val body = response.body().decodeToString()
                    body shouldContain "# HELP arc_test_value Проверка"
                    body shouldContain "arc_test_value $value"
                    body shouldContain "arc_metrics_scrape_requests_total"
                }
            }
        }

        "the capacity hint neither truncates a large response nor leaks it into a smaller one" {
            val large = AtomicBoolean(true)
            val registry =
                object : PrometheusMeterRegistry(PrometheusConfig.DEFAULT) {
                    override fun scrape(outputStream: OutputStream) {
                        if (large.getAndSet(false)) {
                            val chunk = ByteArray(64 * 1024) { 'x'.code.toByte() }
                            repeat(65) { outputStream.write(chunk) }
                        }
                        outputStream.write("end\n".toByteArray())
                    }
                }
            withServer(registry) { request ->
                val response = request("/metrics", "GET")
                response.statusCode() shouldBe 200
                val bytes = response.body()
                bytes.size shouldBe 65 * 64 * 1024 + 4
                response.headers().firstValueAsLong("Content-Length").asLong shouldBe bytes.size.toLong()
                bytes.decodeToString(bytes.size - 4) shouldBe "end\n"
                request("/metrics", "GET").body().decodeToString() shouldBe "end\n"
            }
        }

        "a partial scrape is discarded before headers are sent and the next request can recover" {
            val fail = AtomicBoolean(true)
            val registry =
                object : PrometheusMeterRegistry(PrometheusConfig.DEFAULT) {
                    override fun scrape(outputStream: OutputStream) {
                        if (fail.getAndSet(false)) {
                            outputStream.write("partial".toByteArray())
                            throw IOException("test failure")
                        }
                        super.scrape(outputStream)
                    }
                }
            withServer(registry) { request ->
                request("/metrics", "POST").statusCode() shouldBe 405
                request("/health", "GET").body().decodeToString() shouldBe "ok\n"
                val response = request("/metrics", "GET")
                response.statusCode() shouldBe 500
                response.body().decodeToString() shouldBe "error\n"
                val recovered = request("/metrics", "GET")
                recovered.statusCode() shouldBe 200
                recovered.body().decodeToString() shouldContain "arc_metrics_scrape_failures_total 1.0"
            }
        }
    })

private fun withServer(
    registry: PrometheusMeterRegistry,
    test: ((String, String) -> HttpResponse<ByteArray>) -> Unit,
) {
    val directory = Files.createTempDirectory("arc-metrics-http")
    val executor = Executors.newSingleThreadExecutor()
    try {
        Files.writeString(directory.resolve("metrics.yml"), "enabled: true\nbind-host: 127.0.0.1\nbind-port: 0\n")
        val config = MetricsConfig(Config(directory, "metrics.yml"))
        val server = MetricsHttpServer(registry, config, executorFactory = { executor })
        server.start()
        try {
            HttpClient.newHttpClient().use { client ->
                test { path, method ->
                    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.actualPort}$path"))
                        .method(method, HttpRequest.BodyPublishers.noBody()).build()
                    client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                }
            }
        } finally {
            server.stop()
        }
        executor.isShutdown.shouldBeTrue()
    } finally {
        executor.shutdownNow()
        registry.close()
        directory.toFile().deleteRecursively()
    }
}
