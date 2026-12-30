package fun.fengwk.kkstudio.platform.settings;

import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor;
import org.apache.hc.core5.http.io.HttpClientConnection;
import org.apache.hc.core5.http.io.HttpResponseInformationCallback;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.protocol.BasicHttpContext;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.RequestNotSentException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Apache transport for model and plugin requests; every direct route connects to a pinned address.
 */
public final class PolicyHttpRequestSender implements HttpRequestSender, AutoCloseable {

  private static final String PINNED_ROUTE = PolicyHttpRequestSender.class.getName() + ".route";
  private static final String SENDING = PolicyHttpRequestSender.class.getName() + ".sending";
  private static final TimeValue IDLE_CONNECTION_TIMEOUT = TimeValue.ofSeconds(30);

  private final ProxySelector proxySelector;
  private final OutboundDestinationResolver destinationResolver;
  private final CloseableHttpClient client;
  private final ScheduledThreadPoolExecutor requestWatchdog =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().daemon().name("outbound-request-watchdog").factory());

  public PolicyHttpRequestSender(
      ProxySelector proxySelector, OutboundDestinationResolver destinationResolver) {
    this.proxySelector = Objects.requireNonNull(proxySelector, "proxySelector");
    this.destinationResolver = Objects.requireNonNull(destinationResolver, "destinationResolver");
    requestWatchdog.setRemoveOnCancelPolicy(true);
    this.client =
        HttpClients.custom()
            // Callers own the concurrency limits. A pool limit would queue requests behind streams
            // that stay open for minutes.
            .setConnectionManager(
                PoolingHttpClientConnectionManagerBuilder.create()
                    .setMaxConnPerRoute(Integer.MAX_VALUE)
                    .setMaxConnTotal(Integer.MAX_VALUE)
                    .build())
            .evictExpiredConnections()
            .evictIdleConnections(IDLE_CONNECTION_TIMEOUT)
            .setRoutePlanner((target, context) -> (HttpRoute) context.getAttribute(PINNED_ROUTE))
            .setRequestExecutor(new SendMarkingExecutor())
            .disableRedirectHandling()
            .disableAutomaticRetries()
            .disableContentCompression()
            .disableCookieManagement()
            .build();
  }

  @Override
  public Response send(HttpRequest request, Duration responseHeaderTimeout)
      throws IOException, InterruptedException {
    return exchange(
        request, responseHeaderTimeout, responseHeaderTimeout, false, new BasicHttpContext());
  }

  public PluginHttpClient pluginClient() {
    return new PluginHttpClient() {
      @Override
      public void validate(URI destination) throws DestinationException {
        try {
          pinnedRoute(destination);
        } catch (OutboundProxyConflictException conflict) {
          throw new DestinationException(OutboundProxyConflictException.DIAGNOSTIC);
        }
      }

      @Override
      public PluginHttpClient.Response send(HttpRequest request, Duration connectTimeout)
          throws IOException, InterruptedException {
        var context = new BasicHttpContext();
        ApacheResponse response;
        try {
          response =
              exchange(request, request.timeout().orElseThrow(), connectTimeout, true, context);
        } catch (OutboundProxyConflictException conflict) {
          throw new DestinationException(OutboundProxyConflictException.DIAGNOSTIC);
        } catch (DestinationException rejected) {
          throw rejected;
        } catch (IOException failure) {
          throw sending(context) ? failure : new RequestNotSentException(failure.getMessage());
        }
        try {
          return new PluginHttpClient.Response(
              response.statusCode(),
              HttpHeaders.of(response.headers(), (name, value) -> true),
              response.body());
        } catch (RuntimeException | Error failure) {
          response.close();
          throw failure;
        }
      }
    };
  }

  private static boolean sending(HttpContext context) {
    return context.getAttribute(SENDING) != null;
  }

  /** Throws only fixed messages, because plugins and providers may show them. */
  private ApacheResponse exchange(
      HttpRequest request,
      Duration responseHeaderTimeout,
      Duration connectTimeout,
      boolean bounded,
      HttpContext context)
      throws IOException, InterruptedException {
    long deadline = System.nanoTime() + responseHeaderTimeout.toNanos();
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException();
    }
    context.setAttribute(PINNED_ROUTE, pinnedRoute(request.uri()));
    long remaining = deadline - System.nanoTime();
    if (bounded && remaining <= 0) {
      throw new HttpTimeoutException("Outbound HTTP connection timed out");
    }

    HttpUriRequestBase apacheRequest = new HttpUriRequestBase(request.method(), request.uri());
    apacheRequest.setConfig(
        RequestConfig.custom()
            .setRedirectsEnabled(false)
            .setAuthenticationEnabled(false)
            .setConnectionRequestTimeout(Timeout.of(responseHeaderTimeout))
            .setConnectTimeout(Timeout.of(connectTimeout))
            .setResponseTimeout(Timeout.of(responseHeaderTimeout))
            .setHardCancellationEnabled(true)
            .build());
    copyHeaders(request, apacheRequest);

    BodyPublisherInputStream requestBody = null;
    if (request.bodyPublisher().isPresent()) {
      var publisher = request.bodyPublisher().orElseThrow();
      requestBody = new BodyPublisherInputStream(deadline);
      publisher.subscribe(requestBody);
      apacheRequest.setEntity(new InputStreamEntity(requestBody, publisher.contentLength(), null));
    }

    var watchdog =
        bounded
            ? requestWatchdog.schedule(apacheRequest::cancel, remaining, TimeUnit.NANOSECONDS)
            : null;
    try {
      return new ApacheResponse(client.execute(apacheRequest, context));
    } catch (IOException failure) {
      if (Thread.currentThread().isInterrupted()) {
        Thread.currentThread().interrupt();
        throw new InterruptedException();
      }
      boolean sending = sending(context);
      if (apacheRequest.isCancelled() || causedByTimeout(failure)) {
        throw new HttpTimeoutException(
            sending ? "Outbound HTTP request timed out" : "Outbound HTTP connection timed out");
      }
      if (!sending) {
        throw new ConnectException("Outbound HTTP connection failed");
      }
      throw new IOException("Outbound HTTP request failed");
    } finally {
      if (watchdog != null) {
        watchdog.cancel(false);
      }
      if (requestBody != null) {
        requestBody.close();
      }
    }
  }

  @Override
  public void close() throws IOException {
    requestWatchdog.shutdownNow();
    client.close();
  }

  private HttpRoute pinnedRoute(URI uri)
      throws DestinationException, OutboundProxyConflictException {
    InetAddress address = destinationResolver.resolve(uri)[0];
    requireDirectRoute(uri);
    boolean secure = "https".equalsIgnoreCase(uri.getScheme());
    int port = uri.getPort() >= 0 ? uri.getPort() : secure ? 443 : 80;
    String host = uri.getHost();
    if (host.startsWith("[")) {
      host = host.substring(1, host.length() - 1);
    }
    var originalName = new HttpHost(uri.getScheme(), host, port);
    var pinned = new HttpHost(uri.getScheme(), address, host, port);
    return new HttpRoute(pinned, originalName, null, secure);
  }

  private void requireDirectRoute(URI uri)
      throws DestinationException, OutboundProxyConflictException {
    List<Proxy> routes;
    try {
      routes = proxySelector.select(uri);
    } catch (RuntimeException failure) {
      throw new DestinationException("Outbound HTTP route is unavailable");
    }
    if (routes == null || routes.size() != 1 || routes.getFirst() == null) {
      throw new DestinationException("Outbound HTTP route is unavailable");
    }
    if (routes.getFirst().type() != Proxy.Type.DIRECT) {
      throw new OutboundProxyConflictException();
    }
  }

  private static void copyHeaders(HttpRequest source, HttpUriRequestBase target) {
    source
        .headers()
        .map()
        .forEach(
            (name, values) -> {
              if (!name.equalsIgnoreCase("content-length")
                  && !name.equalsIgnoreCase("transfer-encoding")
                  && !name.equalsIgnoreCase("host")) {
                values.forEach(value -> target.addHeader(name, value));
              }
            });
  }

  private static boolean causedByTimeout(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof InterruptedIOException) {
        return true;
      }
    }
    return false;
  }

  /** Runs only after the connection is ready, so its mark separates unsent from possibly sent. */
  private static final class SendMarkingExecutor extends HttpRequestExecutor {

    @Override
    public ClassicHttpResponse execute(
        ClassicHttpRequest request,
        HttpClientConnection connection,
        HttpResponseInformationCallback informationCallback,
        HttpContext context)
        throws IOException, HttpException {
      context.setAttribute(SENDING, Boolean.TRUE);
      return super.execute(request, connection, informationCallback, context);
    }
  }

  private static final class ApacheResponse implements Response {

    private final CloseableHttpResponse response;
    private final List<Header> sourceHeaders;

    private ApacheResponse(CloseableHttpResponse response) {
      this.response = response;
      this.sourceHeaders = List.of(response.getHeaders());
    }

    @Override
    public int statusCode() {
      return response.getCode();
    }

    @Override
    public Map<String, List<String>> headers() {
      Map<String, List<String>> flattened = new LinkedHashMap<>();
      for (Header header : sourceHeaders) {
        flattened
            .computeIfAbsent(header.getName(), ignored -> new ArrayList<>())
            .add(header.getValue());
      }
      flattened.replaceAll((key, value) -> List.copyOf(value));
      return Map.copyOf(flattened);
    }

    @Override
    public String firstHeader(String name) {
      for (Header header : sourceHeaders) {
        if (header.getName().equalsIgnoreCase(name)) {
          return header.getValue();
        }
      }
      return null;
    }

    @Override
    public InputStream body() {
      try {
        if (response.getEntity() == null) {
          return InputStream.nullInputStream();
        }
        return new FilterInputStream(response.getEntity().getContent()) {
          @Override
          public void close() {
            // Closing an unread response must not drain an unbounded upstream body.
            ApacheResponse.this.close();
          }
        };
      } catch (IOException failure) {
        throw new IllegalStateException("Outbound HTTP response is unreadable");
      }
    }

    @Override
    public void close() {
      response.close(CloseMode.IMMEDIATE);
    }
  }

  /** Demand-driven bridge from the JDK publisher to Apache's blocking entity stream. */
  private static final class BodyPublisherInputStream extends InputStream
      implements Flow.Subscriber<ByteBuffer> {

    private final ArrayBlockingQueue<BodySignal> signals = new ArrayBlockingQueue<>(2);
    private final long deadline;
    private Flow.Subscription subscription;
    private volatile boolean closed;
    private boolean ready;
    private ByteBuffer current;
    private boolean complete;

    private BodyPublisherInputStream(long deadline) {
      this.deadline = deadline;
    }

    @Override
    public void onSubscribe(Flow.Subscription next) {
      synchronized (this) {
        if (!closed && subscription == null) {
          subscription = next;
          signals.add(BodyReady.INSTANCE);
          return;
        }
      }
      next.cancel();
    }

    @Override
    public void onNext(ByteBuffer item) {
      if (!signals.offer(new BodyData(item.asReadOnlyBuffer()))) {
        onError(new IllegalStateException());
      }
    }

    @Override
    public void onError(Throwable failure) {
      signals.offer(BodyFailure.INSTANCE);
    }

    @Override
    public void onComplete() {
      signals.offer(BodyEnd.INSTANCE);
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int count = read(one, 0, 1);
      return count < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, buffer.length);
      if (length == 0) {
        return 0;
      }
      while (current == null || !current.hasRemaining()) {
        if (complete || closed) {
          return -1;
        }
        if (ready) {
          subscription.request(1);
        }
        BodySignal signal;
        try {
          // Cancelling the Apache socket cannot wake a reader waiting on the publisher.
          signal = signals.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
          if (signal == null) {
            throw new InterruptedIOException("Outbound request body timed out");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IOException("Outbound request body was interrupted");
        }
        if (signal == BodyReady.INSTANCE) {
          ready = true;
          continue;
        }
        if (signal == BodyEnd.INSTANCE) {
          complete = true;
          return -1;
        }
        if (signal == BodyFailure.INSTANCE) {
          complete = true;
          throw new IOException("Outbound request body publisher failed");
        }
        current = ((BodyData) signal).buffer();
      }
      int count = Math.min(length, current.remaining());
      current.get(buffer, offset, count);
      return count;
    }

    @Override
    public void close() {
      Flow.Subscription currentSubscription;
      synchronized (this) {
        if (closed) {
          return;
        }
        closed = true;
        currentSubscription = subscription;
        signals.offer(BodyEnd.INSTANCE);
      }
      if (currentSubscription != null) {
        currentSubscription.cancel();
      }
    }
  }

  private sealed interface BodySignal permits BodyReady, BodyData, BodyEnd, BodyFailure {}

  private enum BodyReady implements BodySignal {
    INSTANCE
  }

  private record BodyData(ByteBuffer buffer) implements BodySignal {}

  private enum BodyEnd implements BodySignal {
    INSTANCE
  }

  private enum BodyFailure implements BodySignal {
    INSTANCE
  }
}
