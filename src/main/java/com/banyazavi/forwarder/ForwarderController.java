package com.banyazavi.forwarder;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.timeout.TimeoutException;
import io.netty.handler.timeout.WriteTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

@Slf4j
@RestController
public class ForwarderController {

  // Meaningful only for a single connection, so a proxy must not pass them on (RFC 9110, 7.6.1)
  private static final Set<String> HOP_BY_HOP_HEADERS = Set.of("Connection", "Keep-Alive",
      "Proxy-Authenticate", "Proxy-Authorization", "Proxy-Connection", "TE", "Trailer",
      "Transfer-Encoding", "Upgrade");

  /** Not covered by the response timeout; Netty would wait 30 seconds. */
  private static final Duration MAX_CONNECT_TIMEOUT = Duration.ofSeconds(5);

  /** Same as server.max-http-request-header-size; Netty would accept 8 KiB. */
  private static final int MAX_RESPONSE_HEADER_BYTES = 64 * 1024;

  private static final String STALL_HANDLER = "forwarder.stallHandler";

  private final boolean loggingEnabled;
  private final String forwardHost;
  private final WebClient webClient;

  public ForwarderController(@Value("${access.logging.enabled}") boolean loggingEnabled,
      @Value("${forwarder.target-host:}") String forwardHost,
      @Value("${forwarder.response-timeout}") Duration responseTimeout) {
    this.loggingEnabled = loggingEnabled;
    this.forwardHost = validateTarget(forwardHost);

    // The default connector negotiates and decodes gzip by itself; this one leaves bodies untouched
    HttpClient httpClient = HttpClient.create()
        .httpResponseDecoder(decoder -> decoder.maxHeaderSize(MAX_RESPONSE_HEADER_BYTES))
        // Drop the client's own defaults; what the request contains is set after this
        .doOnRequest((request, connection) -> request.requestHeaders()
            .remove(HttpHeaders.USER_AGENT).remove(HttpHeaders.ACCEPT));
    Duration connectTimeout = MAX_CONNECT_TIMEOUT;
    if (responseTimeout.isPositive()) {
      // The response timeout starts when the request is sent, so sending needs a limit of its own
      httpClient = httpClient.responseTimeout(responseTimeout).doOnRequest(
          (request, connection) -> connection.addHandlerLast(STALL_HANDLER,
              new StallHandler(responseTimeout))).doAfterRequest(
          (request, connection) -> connection.removeHandler(STALL_HANDLER));
      if (responseTimeout.compareTo(connectTimeout) < 0) {
        connectTimeout = responseTimeout;
      }
    }
    httpClient = httpClient.option(ChannelOption.CONNECT_TIMEOUT_MILLIS,
        (int) connectTimeout.toMillis());
    this.webClient = WebClient.builder()
        .clientConnector(new ReactorClientHttpConnector(httpClient)).build();
  }

  private static String validateTarget(String target) {
    if (target == null || target.isBlank()) {
      throw new IllegalStateException("Missing required configuration: forwarder.target-host");
    }

    boolean valid;
    try {
      URI uri = new URI(target);
      valid = ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(
          uri.getScheme())) && uri.getHost() != null && uri.getRawQuery() == null
          && uri.getRawFragment() == null;
    } catch (URISyntaxException ex) {
      valid = false;
    }
    if (!valid) {
      throw new IllegalStateException("Invalid forwarder.target-host '" + target
          + "': expected http(s)://host[:port][/path], without underscores in the host name");
    }

    return target.replaceAll("/+$", ""); // Request paths already start with a slash
  }

  @RequestMapping(value = "/**")
  public Mono<Void> forwardRequest(ServerHttpRequest request, ServerHttpResponse response) {

    HttpMethod method = request.getMethod();
    String uri = request.getURI().getRawPath();
    String query = request.getURI().getRawQuery();
    String fullUri = uri + (query != null ? "?" + query : "");
    // Already encoded: passing a String to WebClient would encode it a second time
    URI fullTarget = URI.create(forwardHost + fullUri);

    long contentLength = request.getHeaders().getContentLength();
    boolean chunked = request.getHeaders().containsHeader(HttpHeaders.TRANSFER_ENCODING);

    String clientIp = extractClientIp(request);

    if (loggingEnabled) {
      log.info("{} {}, Content {} bytes, from {}", method, fullUri,
          chunked ? "unknown" : Math.max(contentLength, 0), clientIp);
    }

    WebClient.RequestBodySpec spec = webClient.method(method).uri(fullTarget).headers(headers -> {
      copyHeaders(request.getHeaders(), headers);
      // Let the client derive Host from the target, and tell the target what it was
      List<String> host = headers.remove(HttpHeaders.HOST);
      if (host != null && !headers.containsHeader("X-Forwarded-Host")) {
        headers.put("X-Forwarded-Host", host);
      }
      if (!headers.containsHeader("X-Forwarded-Proto")) {
        headers.set("X-Forwarded-Proto", request.getURI().getScheme());
      }
      headers.set("X-Original-IP", clientIp);
      if (request.getRemoteAddress() != null) {
        List<String> addresses = new ArrayList<>(headers.getOrEmpty("X-Forwarded-For"));
        addresses.add(request.getRemoteAddress().getAddress().getHostAddress());
        headers.set("X-Forwarded-For", String.join(", ", addresses));
      }
    });

    if (chunked || contentLength > 0) {
      spec.body(BodyInserters.fromDataBuffers(
          request.getBody().onErrorMap(ClientDisconnectedException::new)));
    }

    return spec.exchangeToMono(targetResponse -> {
      response.setStatusCode(targetResponse.statusCode());
      copyHeaders(targetResponse.headers().asHttpHeaders(), response.getHeaders());
      if (ServerHttpRequestDecorator.<HttpServerRequest>getNativeRequest(request).version()
          .equals(HttpVersion.HTTP_1_0)) {
        // HTTP/1.0 has no chunks: without a length, the end of the connection ends the body
        ServerHttpResponseDecorator.<HttpServerResponse>getNativeResponse(response)
            .chunkedTransfer(false).keepAlive(false);
      }
      // Flush every chunk so that streaming responses are not held back
      return response.writeAndFlushWith(
          targetResponse.bodyToFlux(DataBuffer.class).map(Mono::just));
    }).onErrorResume(ex -> {
      if (ex instanceof ClientDisconnectedException
          || ex.getCause() instanceof ClientDisconnectedException) {
        log.info("Client disconnected while sending {} {}", method, fullUri);
        return Mono.empty(); // Nobody is left to answer
      }
      Throwable cause = NestedExceptionUtils.getMostSpecificCause(ex);
      log.error("Failed to forward request to {}: {}", fullTarget, cause.toString());
      if (response.isCommitted()) {
        // Too late to change the status: abort the connection instead of faking a complete response
        return Mono.error(ex);
      }
      if (cause instanceof WriteTimeoutException) {
        return writeError(response, HttpStatus.GATEWAY_TIMEOUT, "Sending the request body stalled");
      }
      return cause instanceof TimeoutException || cause instanceof ConnectTimeoutException
          ? writeError(response, HttpStatus.GATEWAY_TIMEOUT, "The target did not respond in time")
          : writeError(response, HttpStatus.BAD_GATEWAY, "No valid response from the target");
    });
  }

  // "source" tells these errors apart from a 502 or 504 returned by the target itself
  private static Mono<Void> writeError(ServerHttpResponse response, HttpStatus status,
      String message) {
    byte[] body = """
        {"source":"forwarder","status":%d,"error":"%s","message":"%s"}""".formatted(status.value(),
        status.getReasonPhrase(), message).getBytes(StandardCharsets.UTF_8);

    response.setStatusCode(status);
    response.getHeaders().clear();
    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
    response.getHeaders().setContentLength(body.length);
    return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
  }

  private static void copyHeaders(HttpHeaders source, HttpHeaders target) {
    Set<String> excluded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    excluded.addAll(HOP_BY_HOP_HEADERS);
    excluded.addAll(source.getConnection());

    source.forEach((name, values) -> {
      if (!excluded.contains(name)) {
        target.addAll(name, values);
      }
    });
  }

  /**
   * Fails a request when no data moves in either direction for a while, be it because the client
   * stopped sending or because the target stopped reading. Slow but steady transfers go on.
   */
  private static class StallHandler extends IdleStateHandler {

    StallHandler(Duration limit) {
      super(true, 0, 0, limit.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    protected void channelIdle(ChannelHandlerContext ctx, IdleStateEvent event) {
      ctx.fireExceptionCaught(WriteTimeoutException.INSTANCE);
      ctx.close();
    }
  }

  /** Marks a failure to read the request, which is not the target's fault. */
  private static class ClientDisconnectedException extends RuntimeException {

    ClientDisconnectedException(Throwable cause) {
      super(cause);
    }
  }

  private String extractClientIp(ServerHttpRequest request) {
    String ip;
    List<String> header = request.getHeaders().get("X-Forwarded-For");

    if (header != null && !header.isEmpty()) {
      ip = header.get(0).split(",")[0].trim();
    } else if (request.getRemoteAddress() != null) {
      ip = request.getRemoteAddress().getAddress().getHostAddress();
    } else {
      ip = "unknown";
    }

    return ip;
  }
}
