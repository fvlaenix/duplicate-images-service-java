package com.fvlaenix.duplicate

import duplicate.metrics.GrpcMetricsInterceptor
import duplicate.metrics.MetricsHttpServer
import duplicate.metrics.ServiceMetrics
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The `/metrics` endpoint and the metrics that do not need the database or S3 (QUEEMPORIUM-33). */
class MetricsEndpointTest {
  private lateinit var registry: PrometheusMeterRegistry
  private lateinit var metrics: ServiceMetrics
  private lateinit var server: MetricsHttpServer

  @BeforeEach
  fun setUp() {
    registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    metrics = ServiceMetrics(registry)
    server = MetricsHttpServer(0) { registry.scrape() }
    server.start()
  }

  @AfterEach
  fun tearDown() {
    server.close()
    registry.close()
  }

  private fun request(path: String, method: String = "GET"): Triple<Int, String?, String> {
    val connection = URL("http://localhost:${server.port}$path").openConnection() as HttpURLConnection
    connection.requestMethod = method
    val code = connection.responseCode
    val body = (if (code < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.readText()?.replace(",}", "}") ?: "" // the format has a comma before }
    return Triple(code, connection.contentType, body)
  }

  @Test
  fun `endpoint answers in the prometheus text format with the key metrics`() {
    val (code, contentType, body) = request("/metrics")

    assertEquals(200, code)
    assertTrue(contentType!!.startsWith("text/plain"), contentType)
    listOf(
      "duplicate_search_seconds_bucket{operation=\"add\",phase=\"sql\"",
      "duplicate_search_seconds_count{operation=\"check\",phase=\"compare\"",
      "duplicate_candidates_bucket{operation=\"add\"",
      "duplicate_found_count{operation=\"check\"",
      "duplicate_s3_downloads_count",
      "duplicate_group_lock_wait_seconds_count",
      "duplicate_add_transaction_seconds_count",
      "duplicate_image_flat_total",
      "duplicate_image_hashed_total",
      "duplicate_image_decode_failures_total{reason=\"unsupported_format\"}",
      "duplicate_image_scaled_total{limit=\"width\"}",
      "duplicate_group_rows_updated_seconds"
    ).forEach { assertTrue(body.contains(it), "no '$it' in /metrics:\n$body") }
  }

  @Test
  fun `other paths and methods are refused`() {
    assertEquals(404, request("/").first)
    assertEquals(404, request("/metrics/extra").first)
    assertEquals(405, request("/metrics", "POST").first)
    assertEquals(200, request("/metrics", "HEAD").first)
  }

  @Test
  fun `endpoint shows the values recorded after the start`() {
    metrics.decodeFailures(ServiceMetrics.REASON_IO_EXCEPTION).increment()
    metrics.candidates("add").record(60.0)

    val body = request("/metrics").third
    assertTrue(body.contains("duplicate_image_decode_failures_total{reason=\"io_exception\"} 1.0"), body)
    // 60 candidates are above the 50 bucket: the share of "more than 50" is computed from these two series
    assertTrue(body.contains("duplicate_candidates_bucket{operation=\"add\",le=\"50.0\"} 0.0"), body)
    assertTrue(body.contains("duplicate_candidates_count{operation=\"add\"} 1.0"), body)
  }

  @Test
  fun `flat images are counted by the deviation of the 8x8 grid`() {
    val flat = List(8) { List(8) { 128 } }
    val almostFlat = List(8) { x -> List(8) { y -> 128 + (x + y) % 2 * 10 } } // sigma 5
    val contrast = List(8) { x -> List(8) { y -> if ((x + y) % 2 == 0) 0 else 255 } }

    metrics.recordHash(flat)
    metrics.recordHash(almostFlat)
    metrics.recordHash(contrast)

    assertEquals(3.0, metrics.hashed().count())
    assertEquals(2.0, metrics.flat().count())
  }

  @Test
  fun `group sizes are replaced on every update and their number is capped`() {
    metrics.updateGroupRows(mapOf("G1" to 10, "G2" to 20), nowSeconds = 1000)
    var body = request("/metrics").third
    assertTrue(body.contains("duplicate_group_rows{group=\"G1\"} 10.0"), body)
    assertTrue(body.contains("duplicate_group_rows{group=\"G2\"} 20.0"), body)
    assertTrue(body.contains("duplicate_group_rows_updated_seconds 1000.0"), body)

    metrics.updateGroupRows(mapOf("G2" to 21))
    body = request("/metrics").third
    assertTrue(!body.contains("group=\"G1\""), "a group that is gone should disappear:\n$body")
    assertTrue(body.contains("duplicate_group_rows{group=\"G2\"} 21.0"), body)

    val many = (1..ServiceMetrics.MAX_GROUPS + 30).associate { "g$it" to it.toLong() }
    metrics.updateGroupRows(many)
    val series = request("/metrics").third.lines().count { it.startsWith("duplicate_group_rows{") }
    assertEquals(ServiceMetrics.MAX_GROUPS + 1, series, "the biggest groups and one `other`")
    assertNotNull(registry.find("duplicate.group.rows").tag("group", "other").gauge())
  }

  @Test
  fun `grpc calls are counted by method and code`() {
    val interceptor = GrpcMetricsInterceptor(registry)
    val method = io.grpc.MethodDescriptor.newBuilder<String, String>()
      .setType(io.grpc.MethodDescriptor.MethodType.UNARY)
      .setFullMethodName("pkg.Service/Ping")
      .setRequestMarshaller(StringMarshaller)
      .setResponseMarshaller(StringMarshaller)
      .build()
    val call = object : io.grpc.ServerCall<String, String>() {
      override fun request(numMessages: Int) {}
      override fun sendHeaders(headers: io.grpc.Metadata) {}
      override fun sendMessage(message: String) {}
      override fun close(status: io.grpc.Status, trailers: io.grpc.Metadata) {}
      override fun isCancelled() = false
      override fun getMethodDescriptor() = method
    }
    val listener = interceptor.interceptCall(call, io.grpc.Metadata(), io.grpc.ServerCallHandler<String, String> { serverCall, _ ->
      serverCall.close(io.grpc.Status.OK, io.grpc.Metadata())
      object : io.grpc.ServerCall.Listener<String>() {}
    })
    assertNotNull(listener)

    val body = request("/metrics").third
    assertTrue(body.contains("grpc_server_calls_total{code=\"OK\",method=\"Ping\"} 1.0"), body)
    assertTrue(body.contains("grpc_server_handling_seconds_count{code=\"OK\",method=\"Ping\"} 1.0"), body)
  }

  @Test
  fun `a port that is taken is an error at creation`() {
    assertFailsWith<java.io.IOException> { MetricsHttpServer(server.port) { "" } }
  }

  private object StringMarshaller : io.grpc.MethodDescriptor.Marshaller<String> {
    override fun stream(value: String) = value.byteInputStream()
    override fun parse(stream: java.io.InputStream) = stream.readBytes().toString(Charsets.UTF_8)
  }
}
