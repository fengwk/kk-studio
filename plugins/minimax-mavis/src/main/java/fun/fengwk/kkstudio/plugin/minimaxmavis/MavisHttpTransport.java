package fun.fengwk.kkstudio.plugin.minimaxmavis;

import fun.fengwk.kkstudio.platform.plugin.support.DeadlineResponseBody;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpSupport;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 基于宿主 {@link PluginHttpClient} 的 Mavis 传输实现。
 *
 * <p>通过宿主客户端验证 destination 并发送单次请求；不做自动重试，因为生成类调用是非幂等的，断连后的结果是不确定的。
 */
public class MavisHttpTransport {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

  private final PluginHttpClient client;

  public MavisHttpTransport(PluginHttpClient client) {
    this.client = client;
  }

  public MavisHttpResponse send(MavisHttpRequest request) {
    HttpRequest httpRequest;
    try {
      httpRequest = build(request);
    } catch (IllegalArgumentException error) {
      throw new MavisTransportException(error.getClass().getSimpleName());
    }
    long deadline = System.nanoTime() + request.timeout().toNanos();
    try {
      client.validate(httpRequest.uri());
      PluginHttpClient.Response response = client.send(httpRequest, CONNECT_TIMEOUT);
      try (InputStream body = new DeadlineResponseBody(response.body(), deadline)) {
        if (PluginHttpSupport.isAuthRejected(response.statusCode())) {
          return new MavisHttpResponse(response.statusCode(), "");
        }
        return new MavisHttpResponse(
            response.statusCode(),
            new String(
                PluginHttpSupport.readBounded(body, MAX_RESPONSE_BYTES), StandardCharsets.UTF_8));
      }
    } catch (PluginHttpClient.DestinationException error) {
      throw new MavisTransportException(error.getMessage());
    } catch (IOException error) {
      throw new MavisTransportException(error.getClass().getSimpleName());
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new MavisTransportException(error.getClass().getSimpleName());
    }
  }

  private static HttpRequest build(MavisHttpRequest request) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(request.url())).timeout(request.timeout());
    request.headers().forEach(builder::header);
    if ("GET".equals(request.method())) {
      builder.GET();
    } else {
      builder.method(
          request.method(),
          request.body() == null
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8));
    }
    return builder.build();
  }
}
