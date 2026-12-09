package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.plugin.support.DeadlineResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

/**
 * 仅访问固定的 models.dev HTTPS 端点；响应头和正文共用 20 秒截止时间、响应上限 32 MiB、禁止重定向。
 *
 * <p>Content-Type 必须是 JSON，HTML 或任意错误页不会被当作目录解析。下载结果只保留内存字符串，不落库。
 */
@Component
public class ModelsDevCatalogTransport implements ModelCatalogTransport {

  static final int MAX_BYTES = 32 * 1024 * 1024;
  static final Duration TIMEOUT = Duration.ofSeconds(20);
  static final URI ENDPOINT = URI.create("https://models.dev/experimental/v2.0/api.json");

  private final URI endpoint;
  private final Duration timeout;
  private final HttpClient httpClient;

  @Autowired
  public ModelsDevCatalogTransport(@Qualifier("systemProxySelector") ProxySelector proxySelector) {
    this(proxySelector, ENDPOINT, TIMEOUT);
  }

  ModelsDevCatalogTransport(ProxySelector proxySelector, URI endpoint, Duration timeout) {
    this.endpoint = endpoint;
    this.timeout = timeout;
    this.httpClient =
        HttpClient.newBuilder()
            .proxy(proxySelector)
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  @Override
  public String fetch() {
    HttpRequest request =
        HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header("Accept", "application/json")
            .GET()
            .build();
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    try {
      HttpResponse<InputStream> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream body = new DeadlineResponseBody(response.body(), deadlineNanos)) {
        if (response.statusCode() != 200) {
          throw new ModelCatalogFetchException("models.dev returned HTTP " + response.statusCode());
        }
        String contentType = response.headers().firstValue("content-type").orElse("");
        if (!contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
          throw new ModelCatalogFetchException("models.dev did not return JSON");
        }
        return readBounded(body);
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new ModelCatalogFetchException("catalog refresh was interrupted");
    } catch (HttpTimeoutException error) {
      throw new ModelCatalogFetchException("models.dev request timed out");
    } catch (IOException error) {
      throw new ModelCatalogFetchException("models.dev is unavailable");
    }
  }

  @PreDestroy
  public void close() {
    httpClient.close();
  }

  static String readBounded(InputStream body) throws IOException {
    byte[] buffer = new byte[8192];
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    int read;
    while ((read = body.read(buffer)) != -1) {
      if (output.size() + read > MAX_BYTES) {
        throw new ModelCatalogFetchException("catalog response exceeds 32 MiB");
      }
      output.write(buffer, 0, read);
    }
    return output.toString(StandardCharsets.UTF_8);
  }
}
