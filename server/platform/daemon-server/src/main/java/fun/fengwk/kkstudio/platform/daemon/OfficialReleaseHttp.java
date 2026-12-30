package fun.fengwk.kkstudio.platform.daemon;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 官方发布只读传输：只允许 HTTPS 官方 GitHub 主机，手动跟随有限次官方重定向，并对正文大小设上界。
 *
 * <p>GitHub Release 资产下载会 302 到 {@code *.githubusercontent.com} 的 CDN；因此这里刻意不关闭重定向，而是显式约束每一次
 * 跳转：方案必须是 https、主机必须是 {@code github.com} / {@code api.github.com} / {@code
 * *.githubusercontent.com}，跳转次数有限。 任何越界跳转、非 200 响应或超限正文都收敛为失败，绝不回退到任意地址。
 */
public final class OfficialReleaseHttp {

  /** 允许的重定向跳数上界。 */
  private static final int MAX_REDIRECTS = 5;

  /** 校验文件/元数据这类小正文的上界。 */
  public static final int MAX_TEXT_BODY_BYTES = 512 * 1024;

  private static final String USER_AGENT = "kk-studio-official-release";

  @FunctionalInterface
  interface Sender {
    HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException;
  }

  private final Sender sender;
  private final Duration timeout;

  public OfficialReleaseHttp(Duration timeout) {
    this.timeout = timeout;
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    this.sender = request -> client.send(request, HttpResponse.BodyHandlers.ofInputStream());
  }

  OfficialReleaseHttp(Duration timeout, Sender sender) {
    this.timeout = timeout;
    this.sender = sender;
  }

  /** GET 一个受限官方 URL 的有界正文；越界、超限或非 200 都返回空。 */
  public Optional<byte[]> get(String url, int maxBytes) {
    if (Thread.currentThread().isInterrupted()) {
      return Optional.empty();
    }
    // ofInputStream 收到响应头即返回；所有跳转和正文读取共用一次等待预算。
    long deadline = System.nanoTime() + timeout.toNanos();
    var task = new FutureTask<>(() -> fetch(url, maxBytes));
    Thread.startVirtualThread(task);
    try {
      return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (TimeoutException error) {
      return Optional.empty();
    } catch (ExecutionException error) {
      if (error.getCause() instanceof Error cause) {
        throw cause;
      }
      throw (RuntimeException) error.getCause();
    } finally {
      task.cancel(true);
    }
  }

  private Optional<byte[]> fetch(String url, int maxBytes) {
    try {
      HttpResponse<InputStream> response = follow(url, "GET");
      if (response == null) {
        return Optional.empty();
      }
      return readResponse(response.statusCode(), response.body(), maxBytes);
    } catch (IOException error) {
      return Optional.empty();
    }
  }

  static Optional<byte[]> readResponse(int status, InputStream body, int maxBytes)
      throws IOException {
    try (body) {
      if (status != 200) {
        return Optional.empty();
      }
      byte[] content = readBounded(body, maxBytes);
      return content == null ? Optional.empty() : Optional.of(content);
    }
  }

  /** 手动跟随有限次官方重定向，返回最终响应；任何越界跳转都返回 null。 */
  private HttpResponse<InputStream> follow(String url, String method) throws IOException {
    URI uri;
    try {
      uri = parseAllowed(url);
    } catch (IllegalArgumentException error) {
      return null;
    }
    for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
      HttpRequest request =
          HttpRequest.newBuilder(uri)
              .timeout(timeout)
              .header("User-Agent", USER_AGENT)
              .method(method, HttpRequest.BodyPublishers.noBody())
              .build();
      HttpResponse<InputStream> response = send(request);
      if (response == null) {
        return null;
      }
      int status = response.statusCode();
      if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
        return response;
      }
      closeQuietly(response);
      Optional<String> location = response.headers().firstValue("Location");
      if (location.isEmpty()) {
        return null;
      }
      try {
        uri = parseAllowed(uri.resolve(location.get()).toString());
      } catch (IllegalArgumentException error) {
        return null;
      }
    }
    return null;
  }

  private HttpResponse<InputStream> send(HttpRequest request) throws IOException {
    try {
      return sender.send(request);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IOException("official release request interrupted", error);
    }
  }

  /** 解析并校验一个官方 URL：https + 允许主机。 */
  static URI parseAllowed(String url) {
    URI uri = URI.create(url);
    if (!isAllowed(uri)) {
      throw new IllegalArgumentException("not an official release URL: " + url);
    }
    return uri;
  }

  static boolean isAllowed(URI uri) {
    if (!"https".equalsIgnoreCase(uri.getScheme())) {
      return false;
    }
    String host = uri.getHost();
    if (host == null) {
      return false;
    }
    String normalized = host.toLowerCase(Locale.ROOT);
    return normalized.equals("github.com")
        || normalized.equals("api.github.com")
        || normalized.endsWith(".githubusercontent.com");
  }

  private static byte[] readBounded(InputStream input, int maxBytes) throws IOException {
    byte[] buffer = new byte[8192];
    ByteArrayOutputStream collected = new ByteArrayOutputStream();
    int total = 0;
    int read;
    while ((read = input.read(buffer)) != -1) {
      total += read;
      if (total > maxBytes) {
        return null;
      }
      collected.write(buffer, 0, read);
    }
    return collected.toByteArray();
  }

  private static void closeQuietly(HttpResponse<InputStream> response) {
    try {
      response.body().close();
    } catch (IOException ignored) {
      // 已经决定跟随/放弃该响应，关闭失败不影响判定。
    }
  }
}
