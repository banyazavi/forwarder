package com.banyazavi.forwarder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {"access.logging.enabled=true", "forwarder.response-timeout=1s"})
@Timeout(10)
class ForwarderControllerTests {

  private static final DisposableServer TARGET = HttpServer.create().host("localhost").port(0)
      .httpRequestDecoder(
          decoder -> decoder.maxInitialLineLength(64 * 1024).maxHeaderSize(64 * 1024))
      .route(routes -> routes
          .post("/upload", (req, res) -> res
              .header("X-Seen-Length", String.valueOf(req.requestHeaders().get("Content-Length")))
              .header("X-Seen-Encoding",
                  String.valueOf(req.requestHeaders().get("Transfer-Encoding")))
              .send(req.receive().retain()))
          .get("/missing", (req, res) -> res.status(404).sendString(Mono.just("no such thing")))
          .get("/broken", (req, res) -> res.status(500).sendString(Mono.just("target failed")))
          .get("/moved", (req, res) -> res.status(302).header("Location", "/elsewhere").send())
          .get("/empty", (req, res) -> res.status(204).send())
          .head("/head", (req, res) -> res.header("Content-Length", "123").send())
          .get("/cookies", (req, res) -> res.addHeader("Set-Cookie", "a=1")
              .addHeader("Set-Cookie", "b=2").send())
          .get("/headers", (req, res) -> res.sendString(Mono.just(
              req.requestHeaders().get("Host") + "|" + req.requestHeaders().get("X-Original-IP")
                  + "|" + req.requestHeaders().get("X-Forwarded-Host") + "|"
                  + req.requestHeaders().get("X-Forwarded-Proto") + "|"
                  + req.requestHeaders().get("X-Forwarded-For"))))
          .get("/defaults", (req, res) -> res.sendString(Flux.just(
              req.requestHeaders().get("User-Agent") + "|", req.requestHeaders().get("Accept")
                  + "|end")))
          .post("/received", (req, res) -> res.sendString(
              req.receive().aggregate().asByteArray().map(body -> "" + body.length)))
          .post("/unread", (req, res) -> Mono.never())
          .options("/cors", (req, res) -> res.status(204)
              .header("Access-Control-Allow-Origin",
                  String.valueOf(req.requestHeaders().get("Origin"))).send())
          .get("/large-headers", (req, res) -> res
              .header("X-Large", req.requestHeaders().get("X-Large")).send())
          .get("/silent", (req, res) -> Mono.never())
          .get("/stalled", (req, res) -> res.sendString(
              Flux.just("partial").concatWith(Mono.never()), StandardCharsets.UTF_8))
          .get("/encoded", (req, res) -> res.header("Content-Encoding", "gzip")
              .header("Content-Length", "3")
              .header("X-Seen-Accept", String.valueOf(req.requestHeaders().get("Accept-Encoding")))
              .sendByteArray(Mono.just(new byte[]{1, 2, 3})))
          .get("/truncated", (req, res) -> res.header("Content-Length", "100")
              .sendString(Flux.just("partial").concatWith(
                  Mono.delay(Duration.ofMillis(200)).then(Mono.error(new RuntimeException())))))
          .get("/disconnect", (req, res) -> {
            req.withConnection(connection -> connection.channel().close());
            return Mono.never();
          })
          .route(req -> req.uri().startsWith("/uri"),
              (req, res) -> res.sendString(Mono.just(req.uri()))))
      .bindNow();

  private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
      .build();

  @LocalServerPort
  private int port;

  @DynamicPropertySource
  static void targetHost(DynamicPropertyRegistry registry) {
    registry.add("forwarder.target-host", () -> "http://localhost:" + TARGET.port());
  }

  @AfterAll
  static void stopTarget() {
    TARGET.disposeNow();
  }

  @Test
  void returnsTargetErrorStatusAndBody() throws Exception {
    HttpResponse<String> missing = get("/missing");
    assertThat(missing.statusCode()).isEqualTo(404);
    assertThat(missing.body()).isEqualTo("no such thing");

    HttpResponse<String> broken = get("/broken");
    assertThat(broken.statusCode()).isEqualTo(500);
    assertThat(broken.body()).isEqualTo("target failed");
  }

  @Test
  void returnsResponsesWithoutBody() throws Exception {
    HttpResponse<String> moved = get("/moved");
    assertThat(moved.statusCode()).isEqualTo(302);
    assertThat(moved.headers().firstValue("Location")).hasValue("/elsewhere");

    assertThat(get("/empty").statusCode()).isEqualTo(204);

    HttpResponse<String> head = client.send(
        request("/head").method("HEAD", BodyPublishers.noBody()).build(), BodyHandlers.ofString());
    assertThat(head.statusCode()).isEqualTo(200);
    assertThat(head.headers().firstValue("Content-Length")).hasValue("123");
  }

  @Test
  void keepsRepeatedResponseHeaders() throws Exception {
    assertThat(get("/cookies").headers().allValues("Set-Cookie")).containsExactly("a=1", "b=2");
  }

  @Test
  void keepsUriEncoding() throws Exception {
    String uri = "/uri/a%20b%2Fc/%ED%95%9C?q=x%26y%3D1&t=%7Bid%7D&plus=a+b";
    assertThat(get(uri).body()).isEqualTo(uri);
  }

  @Test
  void keepsLongUriAndLargeHeaders() throws Exception {
    String uri = "/uri/" + "x".repeat(30_000);
    assertThat(get(uri).body()).isEqualTo(uri);

    String value = "x".repeat(30_000);
    HttpResponse<String> response = client.send(
        request("/large-headers").header("X-Large", value).build(), BodyHandlers.ofString());
    assertThat(response.headers().firstValue("X-Large")).hasValue(value);
  }

  @Test
  void keepsLargeBinaryBody() throws Exception {
    byte[] body = randomBytes();

    HttpResponse<byte[]> response = client.send(
        request("/upload").header("Content-Type", "application/octet-stream")
            .POST(BodyPublishers.ofByteArray(body)).build(), BodyHandlers.ofByteArray());

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("X-Seen-Length")).hasValue("" + body.length);
    assertThat(response.headers().firstValue("X-Seen-Encoding")).hasValue("null");
    assertThat(response.body()).isEqualTo(body);
  }

  @Test
  void keepsChunkedBody() throws Exception {
    byte[] body = randomBytes();

    HttpResponse<byte[]> response = client.send(request("/upload").POST(
            BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body))).build(),
        BodyHandlers.ofByteArray());

    assertThat(response.headers().firstValue("X-Seen-Length")).hasValue("null");
    assertThat(response.headers().firstValue("X-Seen-Encoding")).hasValue("chunked");
    assertThat(response.body()).isEqualTo(body);
  }

  @Test
  void leavesContentEncodingToTheEnds() throws Exception {
    HttpResponse<byte[]> response = client.send(request("/encoded").build(),
        BodyHandlers.ofByteArray());

    assertThat(response.headers().firstValue("X-Seen-Accept")).hasValue("null");
    assertThat(response.headers().firstValue("Content-Encoding")).hasValue("gzip");
    assertThat(response.headers().firstValue("Content-Length")).hasValue("3");
    assertThat(response.body()).containsExactly(1, 2, 3);
  }

  @Test
  void sendsTargetHostAndOriginalAddresses() throws Exception {
    HttpResponse<String> direct = client.send(
        request("/headers").header("X-Forwarded-For", "203.0.113.7, 10.0.0.1").build(),
        BodyHandlers.ofString());
    assertThat(direct.body()).isEqualTo(
        "localhost:" + TARGET.port() + "|203.0.113.7|127.0.0.1:" + port
            + "|http|203.0.113.7, 10.0.0.1, 127.0.0.1");

    HttpResponse<String> behindProxy = client.send(
        request("/headers").header("X-Forwarded-For", "203.0.113.7")
            .header("X-Forwarded-Host", "www.example.com").header("X-Forwarded-Proto", "https")
            .build(), BodyHandlers.ofString());
    assertThat(behindProxy.body()).endsWith("|www.example.com|https|203.0.113.7, 127.0.0.1");

    assertThat(get("/headers").body()).endsWith("|127.0.0.1");
  }

  @Test
  void forwardsOptions() throws Exception {
    HttpResponse<String> response = client.send(
        request("/cors").method("OPTIONS", BodyPublishers.noBody()).build(),
        BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(204);
    assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).hasValue("null");
  }

  @Test
  void forwardsCorsPreFlight() throws Exception {
    // java.net.http.HttpClient does not allow the Access-Control-Request-Method header
    try (Socket socket = new Socket("localhost", port)) {
      socket.getOutputStream().write(("""
          OPTIONS /cors HTTP/1.1\r
          Host: localhost\r
          Origin: http://a.example\r
          Access-Control-Request-Method: POST\r
          Connection: close\r
          \r
          """).getBytes(StandardCharsets.US_ASCII));

      assertThat(new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII))
          .startsWith("HTTP/1.1 204").containsIgnoringCase(
              "Access-Control-Allow-Origin: http://a.example");
    }
  }

  @Test
  void reportsItsOwnErrors() throws Exception {
    HttpResponse<String> disconnected = get("/disconnect");
    assertThat(disconnected.statusCode()).isEqualTo(502);
    assertThat(disconnected.headers().firstValue("Content-Type")).hasValue("application/json");
    assertThat(disconnected.body()).isEqualTo("{\"source\":\"forwarder\",\"status\":502,"
        + "\"error\":\"Bad Gateway\",\"message\":\"No valid response from the target\"}");

    HttpResponse<String> silent = get("/silent");
    assertThat(silent.statusCode()).isEqualTo(504);
    assertThat(silent.body()).isEqualTo("{\"source\":\"forwarder\",\"status\":504,"
        + "\"error\":\"Gateway Timeout\",\"message\":\"The target did not respond in time\"}");
  }

  @Test
  void addsNoDefaultHeaders() throws Exception {
    assertThat(exchangeRaw("GET /defaults HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n"))
        .contains("null|").contains("null|end");
    assertThat(exchangeRaw("GET /defaults HTTP/1.1\r\nHost: a\r\nConnection: close\r\n"
        + "User-Agent: test\r\nAccept: text/plain\r\n\r\n"))
        .contains("test|").contains("text/plain|end");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Connection: keep-alive\r\n"})
  void sendsNoChunksToHttp10Clients(String header) throws Exception {
    assertThat(exchangeRaw("GET /defaults HTTP/1.0\r\n" + header + "\r\n"))
        .doesNotContainIgnoringCase("transfer-encoding").endsWith("\r\n\r\nnull|null|end");
  }

  private String exchangeRaw(String request) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
    }
  }

  @Test
  void givesUpWhenClientStopsSending() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      startUpload(socket, "/received", 100);
      socket.getOutputStream().write(new byte[10]);

      assertThat(readStatusLine(socket)).startsWith("HTTP/1.1 504");
    }
  }

  @Test
  void givesUpWhenTargetStopsReading() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      int size = 100 * 1024 * 1024;
      startUpload(socket, "/unread", size);
      Thread.ofVirtual().start(() -> {
        try {
          socket.getOutputStream().write(new byte[size]);
        } catch (IOException ex) {
          // Expected: the forwarder closes the connection
        }
      });

      assertThat(readStatusLine(socket)).startsWith("HTTP/1.1 504");
    }
  }

  @Test
  void keepsSlowButSteadyUpload() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      startUpload(socket, "/received", 5);
      for (int i = 0; i < 5; i++) {
        Thread.sleep(500); // 2.5 seconds in all, with a timeout of 1 second
        socket.getOutputStream().write('x');
      }

      assertThat(readStatusLine(socket)).startsWith("HTTP/1.1 200");
    }
  }

  private static void startUpload(Socket socket, String uri, int size) throws IOException {
    socket.setSoTimeout(5000);
    socket.getOutputStream().write(("POST " + uri + " HTTP/1.1\r\nHost: localhost\r\n"
        + "Content-Length: " + size + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
  }

  private static String readStatusLine(Socket socket) throws IOException {
    return new BufferedReader(new InputStreamReader(socket.getInputStream(),
        StandardCharsets.US_ASCII)).readLine();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "localhost:8080", "ftp://localhost", "http://", "http://my_host",
      "http://local host", "http://localhost?a=1"})
  void rejectsUnusableTarget(String target) {
    assertThatIllegalStateException().isThrownBy(
            () -> new ForwarderController(false, target, Duration.ZERO))
        .withMessageContaining("forwarder.target-host");
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://localhost:8080", "https://example.com/base/", "HTTP://[::1]:80"})
  void acceptsUsableTarget(String target) {
    assertThatNoException().isThrownBy(
        () -> new ForwarderController(false, target, Duration.ZERO));
  }

  @ParameterizedTest
  @ValueSource(strings = {"/truncated", "/stalled"})
  void doesNotCompleteTruncatedResponse(String uri) {
    assertThat(catchThrowable(() -> get(uri)))
        .isInstanceOf(IOException.class)
        .isNotInstanceOf(HttpTimeoutException.class);
  }

  private HttpResponse<String> get(String uri) throws Exception {
    return client.send(request(uri).build(), BodyHandlers.ofString());
  }

  private HttpRequest.Builder request(String uri) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + uri))
        .timeout(Duration.ofSeconds(5));
  }

  private static byte[] randomBytes() {
    byte[] body = new byte[1024 * 1024];
    new Random(1).nextBytes(body);
    return body;
  }
}
