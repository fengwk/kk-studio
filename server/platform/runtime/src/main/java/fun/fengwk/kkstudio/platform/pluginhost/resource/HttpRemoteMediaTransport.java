package fun.fengwk.kkstudio.platform.pluginhost.resource;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationResolver;

import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * HTTP 媒体传输的生产实现：远端下载与预签名上传共享同一出站策略与连接路由。
 *
 * <ul>
 *   <li>GET 与预签名 PUT 均使用 Apache HttpClient5，由共享 {@link OutboundDestinationResolver} 对实际 DNS
 *       答案统一执行部署出站策略；直连和 HTTP 代理 CONNECT 都固定到已校验 IP，TLS/HTTP 名称保留原域名。代理自身使用普通系统
 *       DNS。自动重定向与重试均禁用，文件上传保持流式。
 * </ul>
 */
final class HttpRemoteMediaTransport implements RemoteMediaTransport {

  private static final TimeValue IDLE_CONNECTION_TIMEOUT = TimeValue.ofSeconds(30);

  private final CloseableHttpClient transferClient;
  private final OutboundDestinationResolver destinationResolver;

  HttpRemoteMediaTransport(
      Duration connectTimeout, OutboundDestinationResolver destinationResolver) {
    this(connectTimeout, destinationResolver, null, ProxySelector.getDefault());
  }

  /** 测试装配：可注入只面向本地测试服务器的 TLS 策略；生产使用系统默认信任与主机名校验。 */
  HttpRemoteMediaTransport(
      Duration connectTimeout,
      OutboundDestinationResolver destinationResolver,
      TlsSocketStrategy tlsStrategy) {
    this(connectTimeout, destinationResolver, tlsStrategy, ProxySelector.getDefault());
  }

  HttpRemoteMediaTransport(
      Duration connectTimeout,
      OutboundDestinationResolver destinationResolver,
      TlsSocketStrategy tlsStrategy,
      ProxySelector proxySelector) {
    Objects.requireNonNull(connectTimeout, "connectTimeout");
    this.destinationResolver = Objects.requireNonNull(destinationResolver, "destinationResolver");
    PoolingHttpClientConnectionManagerBuilder connections =
        // 并发由工具与任务的准入控制；连接池再设上限，只会让同一主机的下载互相排队直到超时。
        PoolingHttpClientConnectionManagerBuilder.create()
            .setMaxConnPerRoute(Integer.MAX_VALUE)
            .setMaxConnTotal(Integer.MAX_VALUE)
            .setDefaultConnectionConfig(
                ConnectionConfig.custom().setConnectTimeout(Timeout.of(connectTimeout)).build());
    if (tlsStrategy != null) {
      connections.setTlsSocketStrategy(tlsStrategy);
    }
    this.transferClient =
        HttpClients.custom()
            .setConnectionManager(connections.build())
            .evictExpiredConnections()
            .evictIdleConnections(IDLE_CONNECTION_TIMEOUT)
            .setRoutePlanner(new PinnedMediaRoutePlanner(destinationResolver, proxySelector))
            .disableRedirectHandling()
            .disableAutomaticRetries()
            .disableCookieManagement()
            .build();
  }

  /**
   * 发起一次 GET。
   *
   * <p>地址解析与校验都由路由器使用共享目的地解析器在选代理及建连前完成，解析失败会在发出请求之前收敛为 {@link PluginResourceUnavailableException}；
   * 响应不可读时 response 会在本次调用内立即关闭。
   *
   * <p>{@code responseTimeout} 只是响应空闲超时，不是整次下载的总期限；总期限由网关的看门狗施加，因此响应体被关闭时必须立刻中止仍在阻塞的读取。
   */
  @Override
  public MediaResponse get(URI uri, Duration timeout) {
    HttpGet request = new HttpGet(uri);
    request.setConfig(
        RequestConfig.custom()
            .setConnectionRequestTimeout(Timeout.of(timeout))
            .setResponseTimeout(Timeout.of(timeout))
            .build());
    CloseableHttpResponse response;
    try {
      response = transferClient.execute(request);
    } catch (PluginResourceUnavailableException error) {
      // 地址准入拒绝必须保持原语义向上传递。
      throw error;
    } catch (IOException | RuntimeException error) {
      throw new PluginResourceUnavailableException("remote media request failed", error);
    }
    try {
      validateRedirectLocation(uri, response);
      HttpEntity entity = response.getEntity();
      InputStream content = entity == null ? InputStream.nullInputStream() : entity.getContent();
      return new MediaResponse(
          response.getCode(),
          flatten(response.getHeaders()),
          new ResponseBodyStream(response, content));
    } catch (PluginResourceUnavailableException error) {
      closeResponse(response, error);
      throw error;
    } catch (IOException | RuntimeException error) {
      // response 已经建立，任何后续失败都必须先把它释放掉，不能把连接留在未关闭状态。
      closeResponse(response, error);
      throw new PluginResourceUnavailableException("remote media response is not readable", error);
    }
  }

  @Override
  public int put(URI uri, Map<String, String> headers, Path file, Duration timeout) {
    try {
      OutboundDestinationPolicy.validateUri(uri);
    } catch (IllegalArgumentException error) {
      throw new PluginResourceUnavailableException("presigned media upload destination is invalid");
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new PluginResourceUnavailableException(
          "presigned media upload was interrupted", new InterruptedException());
    }
    HttpPut request = new HttpPut(uri);
    request.setConfig(
        RequestConfig.custom()
            .setConnectionRequestTimeout(Timeout.of(timeout))
            .setResponseTimeout(Timeout.of(timeout))
            .setHardCancellationEnabled(true)
            .build());
    if (headers != null) {
      for (Map.Entry<String, String> header : headers.entrySet()) {
        if (header.getKey() == null
            || header.getValue() == null
            || RemoteMediaTransport.isRestrictedHeader(header.getKey())) {
          continue;
        }
        request.setHeader(header.getKey(), header.getValue());
      }
    }
    // Apache classic uses blocking IO. Keep the PUT cancellable even when its caller is a platform
    // thread.
    var upload = new FutureTask<>(() -> executePut(uri, request, file));
    Thread.startVirtualThread(upload);
    try {
      return upload.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException error) {
      request.cancel();
      upload.cancel(true);
      Thread.currentThread().interrupt();
      throw new PluginResourceUnavailableException("presigned media upload was interrupted", error);
    } catch (TimeoutException error) {
      request.cancel();
      upload.cancel(true);
      throw new PluginResourceUnavailableException("presigned media upload timed out");
    } catch (ExecutionException error) {
      if (error.getCause() instanceof PluginResourceUnavailableException unavailable) {
        throw unavailable;
      }
      if (error.getCause() instanceof Error fatal) {
        throw fatal;
      }
      throw new PluginResourceUnavailableException("presigned media upload failed");
    }
  }

  private int executePut(URI uri, HttpPut request, Path file) {
    try (InputStream body = Files.newInputStream(file)) {
      request.setEntity(new InputStreamEntity(body, Files.size(file), null));
      CloseableHttpResponse response = transferClient.execute(request);
      try {
        validateRedirectLocation(uri, response);
        return response.getCode();
      } finally {
        response.close(CloseMode.IMMEDIATE);
      }
    } catch (IOException error) {
      if (error instanceof FileNotFoundException || error instanceof NoSuchFileException) {
        throw new PluginResourceUnavailableException("staged media temp file disappeared", error);
      }
      throw new PluginResourceUnavailableException("presigned media upload failed");
    }
  }

  /** 关闭下载与上传共用的客户端与连接池。 */
  @Override
  public void close() throws IOException {
    transferClient.close();
  }

  private static void closeResponse(CloseableHttpResponse response, Throwable failure) {
    try {
      response.close(CloseMode.IMMEDIATE);
    } catch (RuntimeException closeFailure) {
      failure.addSuppressed(closeFailure);
    }
  }

  private void validateRedirectLocation(URI source, CloseableHttpResponse response) {
    Header location = response.getFirstHeader("Location");
    try {
      destinationResolver.validateRedirect(
          source, response.getCode(), location == null ? null : location.getValue());
    } catch (DestinationException error) {
      throw new PluginResourceUnavailableException(
          "remote media redirect destination is not allowed", error);
    }
  }

  private static Map<String, List<String>> flatten(Header[] headers) {
    Map<String, List<String>> flattened = new LinkedHashMap<>();
    for (Header header : headers) {
      if (header.getName() == null || header.getValue() == null) {
        continue;
      }
      flattened.computeIfAbsent(header.getName(), name -> new ArrayList<>()).add(header.getValue());
    }
    flattened.replaceAll((name, values) -> List.copyOf(values));
    return Map.copyOf(flattened);
  }

  /**
   * 让调用方只持有响应体也能释放 HttpClient5 的 response。
   *
   * <p>必须用 {@code CloseMode.IMMEDIATE}：排空路径会一直读到正文结束，服务端停顿时把调用线程一起阻塞住；IMMEDIATE 立刻断开底层连接， 中止仍在阻塞的
   * {@code read}——网关看门狗施加总期限时正依赖「关闭即中止」。正文已读完时连接已归还池，断开是空操作，不破坏复用。
   */
  private static final class ResponseBodyStream extends FilterInputStream {

    private final CloseableHttpResponse response;

    ResponseBodyStream(CloseableHttpResponse response, InputStream content) {
      super(content);
      this.response = response;
    }

    @Override
    public void close() {
      response.close(CloseMode.IMMEDIATE);
    }
  }
}
