package duplicate.metrics

import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Counts gRPC calls and their duration by the method and the final status code (both come from small fixed sets):
 * `grpc_server_calls_total{method,code}` and `grpc_server_handling_seconds{method,code}`.
 */
class GrpcMetricsInterceptor(private val registry: MeterRegistry) : ServerInterceptor {
  override fun <ReqT, RespT> interceptCall(
    call: ServerCall<ReqT, RespT>,
    headers: Metadata,
    next: ServerCallHandler<ReqT, RespT>
  ): ServerCall.Listener<ReqT> {
    val method = call.methodDescriptor.bareMethodName ?: call.methodDescriptor.fullMethodName
    val start = System.nanoTime()
    val wrapped = object : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
      override fun close(status: Status, trailers: Metadata) {
        val code = status.code.name
        registry.counter("grpc.server.calls", "method", method, "code", code).increment()
        Timer.builder("grpc.server.handling")
          .description("Time from the start of the call to its final status")
          .tags("method", method, "code", code)
          .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(30))
          .register(registry)
          .record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
        super.close(status, trailers)
      }
    }
    return next.startCall(wrapped, headers)
  }
}
