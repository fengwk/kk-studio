package fun.fengwk.kkstudio.plugin.opencli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/** Hub 连接检查的传输与凭据契约。 */
class OpenCliHubClientContractTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final String DEFAULT_KEY = "sk-opencli-contract-test";

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @Test
  void rejectsMalformedEnvelope() {
    assertHubFailure(jsonResponse(200, "[1,2,3]"));
    assertHubFailure(response(200, "text/plain", "{}"));
    assertHubFailure(jsonResponse(200, "{\"status\":200,\"code\":\"OK\",\"data\":{}}"));
    assertHubFailure(
        jsonResponse(200, "{\"status\":200,\"code\":\"OK\",\"success\":\"true\",\"data\":{}}"));
    assertHubFailure(
        jsonResponse(200, "{\"status\":200,\"code\":\"OK\",\"success\":false,\"data\":{}}"));
    assertHubFailure(jsonResponse(200, "{\"status\":200,\"code\":\"OK\",\"success\":true}"));
    assertHubFailure(jsonResponse(200, "not-json"));
  }

  @Test
  void onlyAcceptsJsonWithConsistentDeclaredLength() {
    byte[] json = envelope("[]").getBytes(StandardCharsets.UTF_8);
    for (String length : List.of("invalid", "-1", "0", Integer.toString(json.length + 1))) {
      assertHubFailure(
          response(
              200, Map.of("Content-Type", "application/json", "Content-Length", length), json));
    }
    assertHubFailure(response(200, "application/jsonp", envelope("[]")));
    clientReturning(response(200, Map.of("Content-Type", "Application/JSON; charset=utf-8"), json))
        .probeConnection();
  }

  @Test
  void boundsJsonAndErrorBodiesWithoutEchoingRemoteDetail() {
    OpenCliHubClient jsonClient =
        OpenCliHubClientTestFixture.client(
            hub(),
            validCredentialAccess(DEFAULT_KEY),
            new StubHttpClient(
                request ->
                    response(
                        200,
                        "application/json",
                        "{\"status\":200,\"code\":\"OK\",\"data\":\""
                            + "x".repeat(OpenCliHubTransport.MAX_JSON_RESPONSE_BYTES + 1)
                            + "\"}")));
    assertTrue(
        assertThrows(OpenCliHubException.class, jsonClient::probeConnection)
            .getMessage()
            .contains("exceeds local limit"));

    OpenCliHubClient errorClient =
        OpenCliHubClientTestFixture.client(
            hub(),
            validCredentialAccess(DEFAULT_KEY),
            new StubHttpClient(
                request ->
                    response(
                        500,
                        "text/plain",
                        "bad\n" + "x".repeat(OpenCliHubTransport.MAX_ERROR_RESPONSE_BYTES + 1))));
    OpenCliHubException error =
        assertThrows(OpenCliHubException.class, () -> errorClient.probeConnection());
    // 远端错误正文无论是否超限都不进入公开消息，只保留 HTTP 状态。
    assertEquals("OpenCLI Hub HTTP 500", error.getMessage());
    assertFalse(error.getMessage().contains("bad"));
    assertFalse(error.getMessage().contains("[truncated]"));
    assertNull(error.getCause());
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void probeReadAndCloseFailuresNeverExposeSecrets(CapturedOutput output) {
    String marker = "synthetic-probe-body-detail";
    var body =
        new InputStream() {
          boolean closed;

          @Override
          public int read() throws IOException {
            throw new IOException(marker);
          }

          @Override
          public void close() throws IOException {
            closed = true;
            throw new IOException(marker);
          }
        };
    HttpHeaders headers =
        HttpHeaders.of(Map.of("Content-Type", List.of("application/json")), (name, value) -> true);
    var client = clientReturning(new StubHttpResponse(200, headers, body));
    var error = assertThrows(OpenCliHubException.class, client::probeConnection);
    assertTrue(body.closed);
    assertEquals(OpenCliHubException.Kind.PROTOCOL, error.kind());
    assertFalse(chainText(error).contains(marker));
    assertFalse(output.getAll().contains(marker));
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void localTransportThrowableSecretNeverReachesPublicErrorOrLogs(CapturedOutput output) {
    // 本地 transport 失败 message 携带合成凭据 URL：公开异常链与诊断日志都不得出现该 marker。
    String marker = "https://user:s3cr3t@hub.test/private/path?token=abcdef";
    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(
            hub(),
            validCredentialAccess(DEFAULT_KEY),
            new StubHttpClient(
                request -> {
                  throw new IOException("cannot connect to " + marker);
                }));

    OpenCliHubException error =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());

    assertEquals("OpenCLI Hub request failed", error.getMessage());
    assertNull(error.getCause());
    assertFalse(chainText(error).contains("s3cr3t"));
    // 诊断只记录受控 stage 与异常 class，不含 marker、cause 或 suppressed。
    assertTrue(output.getAll().contains("type=IOException"));
    assertFalse(output.getAll().contains("s3cr3t"));
  }

  @Test
  void transportInterruptionAndDisabledClientFailClosed() {
    OpenCliHubClient ioClient =
        OpenCliHubClientTestFixture.client(
            hub(),
            validCredentialAccess(DEFAULT_KEY),
            new StubHttpClient(
                request -> {
                  throw new IOException("offline");
                }));
    assertThrows(OpenCliHubException.class, () -> ioClient.probeConnection());

    OpenCliHubClient interrupted =
        OpenCliHubClientTestFixture.client(
            hub(),
            validCredentialAccess(DEFAULT_KEY),
            new StubHttpClient(
                request -> {
                  throw new InterruptedException("stop");
                }));
    assertThrows(OpenCliHubException.class, () -> interrupted.probeConnection());
    assertTrue(Thread.currentThread().isInterrupted());
    Thread.interrupted();

    OpenCliSettings disabledSettings =
        new OpenCliSettings(false, "http://hub.test:8080", 5_000, 120_000);
    OpenCliHubClient disabled =
        OpenCliHubClientTestFixture.client(
            disabledSettings,
            validCredentialAccess(DEFAULT_KEY),
            new StubHttpClient(
                request -> {
                  throw new AssertionError("disabled client must not send");
                }));
    assertThrows(OpenCliHubException.class, disabled::probeConnection);
  }

  @Test
  void apiKeyRotationFetchesNewKeyPerRequest() {
    AtomicInteger callCount = new AtomicInteger();
    PluginCredentialAccess rotatingAccess =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            int count = callCount.incrementAndGet();
            return validSnapshot("key-" + count);
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        };

    List<String> authHeaders = new ArrayList<>();
    StubHttpClient stubHttp =
        new StubHttpClient(
            request -> {
              authHeaders.add(request.headers().firstValue("Authorization").orElse(null));
              assertEquals(Duration.ofMillis(120_000), request.timeout().orElseThrow());
              return jsonResponse(200, envelope("[]"));
            });

    OpenCliHubClient client = OpenCliHubClientTestFixture.client(hub(), rotatingAccess, stubHttp);

    client.probeConnection();
    client.probeConnection();

    assertEquals(List.of("Bearer key-1", "Bearer key-2"), authHeaders);
    assertEquals(2, callCount.get());
  }

  @Test
  void missingApiKeyThrowsSanitizedException() {
    PluginCredentialAccess noCredential =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            throw new PluginCredentialUnavailableException(
                PluginCredentialUnavailableReason.NOT_CONNECTED, "no static apiKey row");
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        };

    StubHttpClient stubHttp =
        new StubHttpClient(
            request -> {
              throw new AssertionError("must not send request when credential resolution fails");
            });

    OpenCliHubClient client = OpenCliHubClientTestFixture.client(hub(), noCredential, stubHttp);

    OpenCliHubException ex =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals("OpenCLI Hub credential is not available", ex.getMessage());
    assertNull(ex.getCause());
  }

  @Test
  void credentialUnavailableThrowsSanitizedException() {
    PluginCredentialAccess refreshing =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            throw new PluginCredentialUnavailableException(
                PluginCredentialUnavailableReason.AUTH_REFRESHING, "reauth required");
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        };

    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(
            hub(),
            refreshing,
            new StubHttpClient(
                request -> {
                  throw new AssertionError("must not call transport");
                }));

    OpenCliHubException ex = assertThrows(OpenCliHubException.class, client::probeConnection);
    assertEquals("OpenCLI Hub credential is not available", ex.getMessage());
    assertNull(ex.getCause());
  }

  @Test
  void invalidPayloadThrowsAndDoesNotSend() {
    // 1. payload 为 null (snapshot 为 null)
    assertPayloadRejected(null);
    // 2. payload 为空对象 {}
    assertPayloadRejected("{}");
    // 3. payload apiKey 为空字符串
    assertPayloadRejected("{\"apiKey\":\"\"}");
    // 4. payload apiKey 为仅空白
    assertPayloadRejected("{\"apiKey\":\"   \"}");
    // 5. payload apiKey 不为 string (如数字)
    assertPayloadRejected("{\"apiKey\":12345}");
    // 6. payload 为非 JSON 对象（如 JSON array）
    assertPayloadRejected("[\"apiKey\"]");
    // 7. payload 包含未知字段 (严格模式)
    assertPayloadRejected("{\"apiKey\":\"abc\",\"unknownField\":123}");
    assertPayloadRejected("{\"apiKey\":\"abc\",\"instanceId\":\"prod-1\"}");
  }

  @Test
  void rejectsSingleQuotedCredentialJson() {
    assertPayloadRejected("{'apiKey':'invalid-json-key'}");
  }

  private void assertPayloadRejected(String payloadJson) {

    if (payloadJson == null) {
      PluginCredentialAccess nullAccess =
          new PluginCredentialAccess() {
            @Override
            public PluginCredentialSnapshot resolve() {
              return null;
            }

            @Override
            public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
              return false;
            }
          };

      OpenCliHubClient client =
          OpenCliHubClientTestFixture.client(
              hub(),
              nullAccess,
              new StubHttpClient(
                  request -> {
                    throw new AssertionError(
                        "transport must not be called when payload is invalid");
                  }));

      OpenCliHubException ex =
          assertThrows(OpenCliHubException.class, () -> client.probeConnection());
      assertEquals("OpenCLI Hub credential is not available", ex.getMessage());
      assertNull(ex.getCause());
      return;
    }

    PluginCredentialSnapshot badSnapshot =
        new PluginCredentialSnapshot(
            UUID.randomUUID(),
            "opencli",
            PluginCredentialKind.STATIC_KEY,
            null,
            null,
            1L,
            payloadJson);

    PluginCredentialAccess badAccess =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            return badSnapshot;
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        };

    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(
            hub(),
            badAccess,
            new StubHttpClient(
                request -> {
                  throw new AssertionError("transport must not be called when payload is invalid");
                }));

    OpenCliHubException ex =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals("OpenCLI Hub credential payload is invalid", ex.getMessage());
    assertNull(ex.getCause());
  }

  @Test
  void hubReturns401RejectsUsedCredential() {
    assertHttpRejection(401);
  }

  @Test
  void hubReturns403RejectsUsedCredential() {
    assertHttpRejection(403);
  }

  private void assertHttpRejection(int statusCode) {
    AtomicBoolean rejected = new AtomicBoolean();
    PluginCredentialSnapshot snapshot = validSnapshot("revoked-token");
    PluginCredentialAccess access =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            return snapshot;
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot target, String error) {
            if (target == snapshot) {
              rejected.set(true);
            }
            return true;
          }
        };

    StubHttpClient stubHttp =
        new StubHttpClient(request -> response(statusCode, "text/plain", "unauthorized"));

    OpenCliHubClient client = OpenCliHubClientTestFixture.client(hub(), access, stubHttp);

    OpenCliHubException ex =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals("OpenCLI Hub HTTP " + statusCode, ex.getMessage());
    assertEquals(OpenCliHubException.Kind.AUTH_REJECTED, ex.kind());
    assertTrue(rejected.get());
  }

  /** 401 时凭据作废抛出的 Error 原样上抛，且已取得的响应正文必须被关闭。 */
  @Test
  void rejectUsedErrorPropagatesAndStillClosesTheResponseBody() {
    TrackingInputStream body = new TrackingInputStream(new byte[] {1, 2, 3});
    Error injected = new AssertionError("synthetic rejectUsed failure");
    PluginCredentialAccess access =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            return validSnapshot(DEFAULT_KEY);
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            throw injected;
          }
        };

    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(
            hub(), access, new StubHttpClient(request -> bodyResponse(401, body)));

    Error error = assertThrows(Error.class, () -> client.probeConnection());

    assertSame(injected, error, "凭据作废的 Error 不得被吞掉或降级");
    assertTrue(body.closed, "401 失败路径必须释放已取得的响应正文");
  }

  /** 原始主错误与致命关闭错误保留身份，普通关闭错误中的连接秘密不进入异常链或日志。 */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void cleanupPreservesFatalErrorsButSanitizesOrdinaryCloseFailures(CapturedOutput output) {
    String marker = "synthetic-private-transport-detail";
    for (Throwable closeFailure :
        List.of(
            new IOException(marker),
            new IllegalStateException(marker),
            new AssertionError("synthetic fatal close failure"))) {
      AtomicBoolean closed = new AtomicBoolean();
      InputStream body =
          new ByteArrayInputStream(new byte[] {1}) {
            @Override
            public void close() throws IOException {
              closed.set(true);
              if (closeFailure instanceof IOException ioFailure) {
                throw ioFailure;
              }
              if (closeFailure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
              }
              throw (Error) closeFailure;
            }
          };
      Error primary = new AssertionError("synthetic rejection failure");
      PluginCredentialAccess access =
          new PluginCredentialAccess() {
            @Override
            public PluginCredentialSnapshot resolve() {
              return validSnapshot(DEFAULT_KEY);
            }

            @Override
            public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
              throw primary;
            }
          };
      OpenCliHubClient client =
          OpenCliHubClientTestFixture.client(
              hub(), access, new StubHttpClient(request -> bodyResponse(401, body)));

      Error error = assertThrows(Error.class, () -> client.probeConnection());

      assertSame(primary, error);
      assertTrue(closed.get());
      assertEquals(1, error.getSuppressed().length);
      if (closeFailure instanceof Error) {
        assertSame(closeFailure, error.getSuppressed()[0]);
      } else {
        assertTrue(error.getSuppressed()[0] instanceof IOException);
        assertNull(error.getSuppressed()[0].getCause());
      }
      assertFalse(chainText(error).contains(marker));
      assertFalse(output.getAll().contains(marker));
    }
  }

  /** 测试适配器读取响应元数据失败时，已经取得的 JDK 响应正文必须释放。 */
  @Test
  void jdkResponseMetadataFailureClosesAcquiredBody() {
    TrackingInputStream body = new TrackingInputStream(new byte[] {1, 2, 3});
    HttpResponse<InputStream> response =
        new StubHttpResponse(200, HttpHeaders.of(Map.of(), (name, value) -> true), body) {
          @Override
          public HttpHeaders headers() {
            throw new IllegalStateException("synthetic metadata failure");
          }
        };
    OpenCliHubClient client = clientReturning(response);

    assertThrows(IllegalStateException.class, () -> client.probeConnection());
    assertTrue(body.closed);
  }

  /** 错误响应解释阶段抛出的 Error 原样上抛，且正文流必须被关闭。 */
  @Test
  void errorResponseInterpretationErrorPropagatesAndClosesTheBody() {
    TrackingInputStream body = new TrackingInputStream(new byte[] {1, 2, 3});
    Error injected = new StackOverflowError("synthetic drain failure");
    InputStream failing =
        new InputStream() {
          @Override
          public int read() {
            throw injected;
          }

          @Override
          public int read(byte[] buffer, int offset, int length) {
            throw injected;
          }

          @Override
          public void close() throws IOException {
            body.close();
          }
        };

    OpenCliHubClient client = clientReturning(bodyResponse(500, failing));

    Error error = assertThrows(Error.class, () -> client.probeConnection());

    assertSame(injected, error, "响应解释阶段的 Error 不得被吞掉或降级");
    assertTrue(body.closed, "错误响应解释失败后必须释放响应正文");
  }

  /** 非 2xx 的常规失败路径同样释放正文流（真实 stream.closed 回归）。 */
  @Test
  void errorStatusClosesTheResponseBody() {
    TrackingInputStream body = new TrackingInputStream("denied".getBytes(StandardCharsets.UTF_8));
    OpenCliHubClient client = clientReturning(bodyResponse(409, body));

    OpenCliHubException error =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());

    assertEquals("OpenCLI Hub HTTP 409", error.getMessage());
    assertEquals(OpenCliHubException.Kind.HTTP_CLIENT_ERROR, error.kind());
    assertTrue(body.closed);
  }

  /** 验证 HTTP 状态和宿主报告的请求发送状态对应的失败分类。 */
  @Test
  void classifiesHttpClientErrorsNeverConnectedTransportAndAmbiguousFailures() throws Exception {
    for (int status : List.of(400, 409, 429)) {
      OpenCliHubClient client = clientReturning(jsonResponse(status, "{}"));
      OpenCliHubException error =
          assertThrows(OpenCliHubException.class, () -> client.probeConnection());
      assertEquals(OpenCliHubException.Kind.HTTP_CLIENT_ERROR, error.kind());
      assertEquals("OpenCLI Hub HTTP " + status, error.getMessage());
    }
    for (int status : List.of(500, 503)) {
      OpenCliHubClient client = clientReturning(jsonResponse(status, "{}"));
      OpenCliHubException error =
          assertThrows(OpenCliHubException.class, () -> client.probeConnection());
      assertEquals(OpenCliHubException.Kind.HTTP_STATUS, error.kind());
      assertEquals("OpenCLI Hub HTTP " + status, error.getMessage());
    }
    Map<IOException, OpenCliHubException.Kind> kinds =
        Map.of(
            new PluginHttpClient.RequestNotSentException("connection failed"),
            OpenCliHubException.Kind.UNREACHABLE,
            new IOException("private transport detail"),
            OpenCliHubException.Kind.INDETERMINATE);
    for (Map.Entry<IOException, OpenCliHubException.Kind> expected : kinds.entrySet()) {
      PluginHttpClient failing = mock(PluginHttpClient.class);
      doThrow(expected.getKey()).when(failing).send(any(HttpRequest.class), any(Duration.class));
      OpenCliHubClient client =
          OpenCliHubClientTestFixture.client(hub(), validCredentialAccess(DEFAULT_KEY), failing);
      OpenCliHubException error =
          assertThrows(OpenCliHubException.class, () -> client.probeConnection());
      assertEquals(expected.getValue(), error.kind());
      assertFalse(error.getMessage().contains(expected.getKey().getMessage()));
      assertNull(error.getCause());
    }
  }

  @Test
  void closeFencesFurtherRequestsWithoutClosingTheInjectedClient() {
    AtomicInteger sends = new AtomicInteger();
    StubHttpClient stubClient =
        new StubHttpClient(
            request -> {
              sends.incrementAndGet();
              return jsonResponse(200, envelope("[]"));
            });
    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(hub(), validCredentialAccess(DEFAULT_KEY), stubClient);

    client.close();
    client.close();

    assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals(0, sends.get());
  }

  @Test
  void injectedHttpClientIsNotClosedOnClose() {
    AtomicBoolean closeCalled = new AtomicBoolean();
    StubHttpClient stubClient =
        new StubHttpClient(request -> jsonResponse(200, envelope("[]"))) {
          @Override
          public void close() {
            closeCalled.set(true);
          }
        };

    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(hub(), validCredentialAccess(DEFAULT_KEY), stubClient);

    client.close();

    // injected 客户端不可被由 OpenCliHubClient 关闭
    assertFalse(closeCalled.get());
  }

  @Test
  void perRequestCredentialResolutionIsNotDoneAtConstruction() {
    AtomicBoolean resolveCalled = new AtomicBoolean();
    PluginCredentialAccess access =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            resolveCalled.set(true);
            return validSnapshot(DEFAULT_KEY);
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        };

    // 构造阶段不得调用 credentials.resolve()
    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(
            hub(), access, new StubHttpClient(request -> jsonResponse(200, envelope("[]"))));
    assertFalse(resolveCalled.get());

    // 第一次发送请求时才触发 resolve()
    client.probeConnection();
    assertTrue(resolveCalled.get());
  }

  @Test
  void concurrent401WithStaleSnapshotDoesNotAffectNewGeneration() {
    UUID gen1 = UUID.randomUUID();
    UUID gen2 = UUID.randomUUID();
    PluginCredentialSnapshot snapshot1 =
        new PluginCredentialSnapshot(
            gen1,
            "opencli",
            PluginCredentialKind.STATIC_KEY,
            null,
            null,
            0L,
            "{\"apiKey\":\"key-1\"}");
    PluginCredentialSnapshot snapshot2 =
        new PluginCredentialSnapshot(
            gen2,
            "opencli",
            PluginCredentialKind.STATIC_KEY,
            null,
            null,
            0L,
            "{\"apiKey\":\"key-2\"}");

    AtomicReference<PluginCredentialSnapshot> authoritativeStore = new AtomicReference<>(snapshot1);
    AtomicInteger rejectAttemptCount = new AtomicInteger();
    AtomicInteger rejectedCount = new AtomicInteger();

    PluginCredentialAccess casAccess =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            return authoritativeStore.get();
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot target, String error) {
            rejectAttemptCount.incrementAndGet();
            PluginCredentialSnapshot current = authoritativeStore.get();
            // 忠实 CAS：仅当权威 store 当前的代际和版本与传入的 snapshot 完全相同时才作废
            if (current != null
                && current.pluginId().equals(target.pluginId())
                && current.generation().equals(target.generation())
                && current.version() == target.version()
                && authoritativeStore.compareAndSet(current, null)) {
              rejectedCount.incrementAndGet();
              return true;
            }
            return false;
          }
        };

    // 模拟时序：
    // 请求 1 在 resolve() 时拿到 snapshot1（gen1, version 0）
    // 在 HTTP 发送期间，删除并重建为 snapshot2（gen2, version 0）
    // 请求 1 收到 401，客户端忠实传递 snapshot1 调用 rejectUsed
    StubHttpClient stubHttp =
        new StubHttpClient(
            request -> {
              String auth = request.headers().firstValue("Authorization").orElse("");
              if (auth.equals("Bearer key-1")) {
                // 模拟并发更新代际为 snapshot2
                authoritativeStore.set(snapshot2);
                return response(401, "text/plain", "revoked");
              }
              return jsonResponse(200, envelope("[]"));
            });

    OpenCliHubClient client = OpenCliHubClientTestFixture.client(hub(), casAccess, stubHttp);

    // 请求 1 触发 401 并调用 rejectUsed(snapshot1)
    assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals(1, rejectAttemptCount.get());
    assertEquals(0, rejectedCount.get()); // CAS 失败，未作废新代际
    assertEquals(snapshot2, authoritativeStore.get()); // store 依然是 snapshot2

    // 后续请求 2 使用最新的 snapshot2，正常成功
    client.probeConnection();
    assertEquals(snapshot2, authoritativeStore.get());
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void maliciousApiKeyAndTrailingAndDuplicateRejectionsNeverLeakSecret(CapturedOutput output) {
    String secretWithCrlf = "sk-live-secret\r\nInjected-Header: malicious";
    String secretWithUnicode = "sk-live-secret-©-utf8";
    String secretWithNul = "sk-live-secret-\u0000";
    String secretWithDel = "sk-live-secret-\u007f";
    String secretWithSpaces = "sk-live-secret with space";
    String secretTrailing = "sk-live-secret-trailing-token";
    String secretDup1 = "sk-live-secret-dup-first";
    String secretDup2 = "sk-live-secret-dup-second";

    // 控制字符以合法 JSON 编码，确保测试进入 Bearer 校验而非提前在 JSON 解析处失败。
    List<String> badPayloads =
        List.of(
            MAPPER.writeValueAsString(Map.of("apiKey", secretWithCrlf)),
            MAPPER.writeValueAsString(Map.of("apiKey", secretWithUnicode)),
            MAPPER.writeValueAsString(Map.of("apiKey", secretWithNul)),
            MAPPER.writeValueAsString(Map.of("apiKey", secretWithDel)),
            MAPPER.writeValueAsString(Map.of("apiKey", secretWithSpaces)),
            "{\"apiKey\":\"" + secretTrailing + "\"} extra_trailing_token",
            "{\"apiKey\":\"" + secretDup1 + "\",\"apiKey\":\"" + secretDup2 + "\"}");

    for (String badPayload : badPayloads) {
      PluginCredentialSnapshot badSnapshot =
          new PluginCredentialSnapshot(
              UUID.randomUUID(),
              "opencli",
              PluginCredentialKind.STATIC_KEY,
              null,
              null,
              1L,
              badPayload);
      PluginCredentialAccess access =
          new PluginCredentialAccess() {
            @Override
            public PluginCredentialSnapshot resolve() {
              return badSnapshot;
            }

            @Override
            public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
              return false;
            }
          };

      OpenCliHubClient client =
          OpenCliHubClientTestFixture.client(
              hub(),
              access,
              new StubHttpClient(
                  request -> {
                    throw new AssertionError("malicious request must not be sent over transport");
                  }));

      OpenCliHubException ex =
          assertThrows(OpenCliHubException.class, () -> client.probeConnection());
      assertTrue(
          ex.getMessage().equals("OpenCLI Hub credential payload is invalid")
              || ex.getMessage().equals("OpenCLI Hub credential is invalid"));
      assertNull(ex.getCause());
      assertEquals(0, ex.getSuppressed().length);

      // 断言异常链和捕获的诊断日志绝对不包含上述任何 secret 标记
      for (String secretMarker :
          List.of(
              "sk-live-secret", "Injected-Header", "trailing-token", "dup-first", "dup-second")) {
        assertFalse(chainText(ex).contains(secretMarker));
        assertFalse(output.getAll().contains(secretMarker));
      }
    }
  }

  @Test
  void redirectResponsesAreNeverFollowed() {
    StubHttpClient stubHttp =
        new StubHttpClient(
            request ->
                response(
                    302,
                    Map.of(
                        "Location", "http://attacker.test/steal",
                        "Content-Type", "text/plain"),
                    new byte[0]));
    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(hub(), validCredentialAccess(DEFAULT_KEY), stubHttp);
    OpenCliHubException error =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals("OpenCLI Hub HTTP 302", error.getMessage());
  }

  @Test
  void rejectUsedSwallowsStoreExceptionOn401() {
    PluginCredentialSnapshot snapshot = validSnapshot("key-failing-store");
    PluginCredentialAccess failingAccess =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            return snapshot;
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot target, String error) {
            throw new RuntimeException("database lease lost");
          }
        };

    StubHttpClient stubHttp =
        new StubHttpClient(request -> response(401, "text/plain", "unauthorized"));

    OpenCliHubClient client = OpenCliHubClientTestFixture.client(hub(), failingAccess, stubHttp);
    OpenCliHubException ex =
        assertThrows(OpenCliHubException.class, () -> client.probeConnection());
    assertEquals("OpenCLI Hub HTTP 401", ex.getMessage());
  }

  @Test
  void credentialResolutionRuntimeExceptionIsSanitized() {
    PluginCredentialAccess throwingAccess =
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            throw new IllegalStateException("unexpected credential store state");
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        };

    OpenCliHubClient client =
        OpenCliHubClientTestFixture.client(
            hub(),
            throwingAccess,
            new StubHttpClient(
                request -> {
                  throw new AssertionError("transport must not be called");
                }));

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> client.probeConnection());
    assertEquals("OpenCLI Hub credential resolution failed", ex.getMessage());
    assertFalse(
        ex.getMessage().contains("unexpected credential store state"),
        "the raw credential store message must not leak");
    assertNull(ex.getCause(), "the raw failure must not be attached as a cause");
  }

  private static void assertHubFailure(HttpResponse<InputStream> response) {
    OpenCliHubClient client = clientReturning(response);
    assertThrows(OpenCliHubException.class, () -> client.probeConnection());
  }

  private static String envelope(String data) {
    return "{\"status\":200,\"code\":\"OK\",\"success\":true,\"data\":" + data + "}";
  }

  private static OpenCliSettings hub() {
    return new OpenCliSettings(true, "http://hub.test:8080", 5_000, 120_000);
  }

  private static PluginCredentialSnapshot validSnapshot(String apiKey) {
    return new PluginCredentialSnapshot(
        UUID.randomUUID(),
        "opencli",
        PluginCredentialKind.STATIC_KEY,
        null,
        null,
        1L,
        "{\"apiKey\":\"" + apiKey + "\"}");
  }

  private static HttpResponse<InputStream> bodyResponse(int status, InputStream body) {
    return new StubHttpResponse(status, HttpHeaders.of(Map.of(), (name, value) -> true), body);
  }

  private static PluginCredentialAccess validCredentialAccess(String apiKey) {
    return new PluginCredentialAccess() {
      @Override
      public PluginCredentialSnapshot resolve() {
        return validSnapshot(apiKey);
      }

      @Override
      public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
        return false;
      }
    };
  }

  private static OpenCliHubClient clientReturning(HttpResponse<InputStream> response) {
    return OpenCliHubClientTestFixture.client(
        hub(), validCredentialAccess(DEFAULT_KEY), new StubHttpClient(request -> response));
  }

  private static HttpResponse<InputStream> jsonResponse(int status, String body) {
    return response(status, "application/json", body);
  }

  private static HttpResponse<InputStream> response(int status, String contentType, String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return response(
        status,
        Map.of("Content-Type", contentType, "Content-Length", Integer.toString(bytes.length)),
        bytes);
  }

  private static HttpResponse<InputStream> response(
      int status, Map<String, String> headers, byte[] body) {
    HttpHeaders httpHeaders =
        HttpHeaders.of(
            headers.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, entry -> List.of(entry.getValue()))),
            (name, value) -> true);
    return new StubHttpResponse(status, httpHeaders, new ByteArrayInputStream(body));
  }

  private static String messageChain(Throwable error) {
    StringBuilder messages = new StringBuilder();
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (current.getMessage() != null) {
        messages.append(current.getMessage()).append('\n');
      }
    }
    return messages.toString();
  }

  private static String chainText(Throwable error) {
    StringBuilder text = new StringBuilder(messageChain(error));
    for (Throwable current = error; current != null; current = current.getCause()) {
      for (Throwable suppressed : current.getSuppressed()) {
        if (suppressed.getMessage() != null) {
          text.append(suppressed.getMessage()).append('\n');
        }
      }
    }
    return text.toString();
  }

  @FunctionalInterface
  private interface Responder {
    HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException;
  }

  private static class StubHttpClient extends HttpClient {

    private final Responder responder;

    private StubHttpClient(Responder responder) {
      this.responder = responder;
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
      return Optional.empty();
    }

    @Override
    public Optional<Duration> connectTimeout() {
      return Optional.empty();
    }

    @Override
    public Redirect followRedirects() {
      return Redirect.NEVER;
    }

    @Override
    public Optional<ProxySelector> proxy() {
      return Optional.empty();
    }

    @Override
    public SSLContext sslContext() {
      return null;
    }

    @Override
    public SSLParameters sslParameters() {
      return new SSLParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
      return Optional.empty();
    }

    @Override
    public Version version() {
      return Version.HTTP_1_1;
    }

    @Override
    public Optional<Executor> executor() {
      return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> HttpResponse<T> send(
        HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
        throws IOException, InterruptedException {
      return (HttpResponse<T>) responder.send(request);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request,
        HttpResponse.BodyHandler<T> responseBodyHandler,
        HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
      throw new UnsupportedOperationException();
    }
  }

  private static class StubHttpResponse implements HttpResponse<InputStream> {

    private final int status;
    private final HttpHeaders headers;
    private final InputStream body;

    private StubHttpResponse(int status, HttpHeaders headers, InputStream body) {
      this.status = status;
      this.headers = headers;
      this.body = body;
    }

    @Override
    public int statusCode() {
      return status;
    }

    @Override
    public HttpRequest request() {
      return null;
    }

    @Override
    public Optional<HttpResponse<InputStream>> previousResponse() {
      return Optional.empty();
    }

    @Override
    public HttpHeaders headers() {
      return headers;
    }

    @Override
    public InputStream body() {
      return body;
    }

    @Override
    public Optional<SSLSession> sslSession() {
      return Optional.empty();
    }

    @Override
    public URI uri() {
      return URI.create("http://hub.test:8080");
    }

    @Override
    public HttpClient.Version version() {
      return HttpClient.Version.HTTP_1_1;
    }
  }

  private static final class TrackingInputStream extends ByteArrayInputStream {

    private boolean closed;

    private TrackingInputStream(byte[] buffer) {
      super(buffer);
    }

    @Override
    public void close() throws IOException {
      closed = true;
      super.close();
    }
  }
}
