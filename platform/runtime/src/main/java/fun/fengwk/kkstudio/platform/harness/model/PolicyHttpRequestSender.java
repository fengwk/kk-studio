package fun.fengwk.kkstudio.platform.harness.model;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.routing.HttpRoutePlanner;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;

import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Apache transport used by production model requests; every direct route connects to a pinned
 * address.
 */
public final class PolicyHttpRequestSender implements HttpRequestSender, AutoCloseable {

  private final ProxySelector proxySelector;
  private final Supplier<OutboundDestinationPolicy> policySupplier;
  private final CloseableHttpClient client;

  public PolicyHttpRequestSender(
      ProxySelector proxySelector, Supplier<OutboundDestinationPolicy> policySupplier) {
    this.proxySelector = Objects.requireNonNull(proxySelector, "proxySelector");
    this.policySupplier = Objects.requireNonNull(policySupplier, "policySupplier");
    DnsResolver dnsResolver = new DestinationDnsResolver();
    this.client =
        HttpClients.custom()
            .setConnectionManager(
                PoolingHttpClientConnectionManagerBuilder.create()
                    .setDnsResolver(dnsResolver)
                    .build())
            .setRoutePlanner(new PinnedDirectRoutePlanner(dnsResolver))
            .disableRedirectHandling()
            .disableAutomaticRetries()
            .disableContentCompression()
            .disableCookieManagement()
            .build();
  }

  @Override
  public Response send(HttpRequest request, Duration responseHeaderTimeout)
      throws IOException, InterruptedException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(responseHeaderTimeout, "responseHeaderTimeout");
    OutboundDestinationPolicy.validateUri(request.uri());
    requireDirectRoute(request.uri());

    HttpUriRequestBase apacheRequest = new HttpUriRequestBase(request.method(), request.uri());
    apacheRequest.setConfig(
        RequestConfig.custom()
            .setRedirectsEnabled(false)
            .setAuthenticationEnabled(false)
            .setConnectionRequestTimeout(Timeout.of(responseHeaderTimeout))
            .setConnectTimeout(Timeout.of(responseHeaderTimeout))
            .setResponseTimeout(Timeout.of(responseHeaderTimeout))
            .setHardCancellationEnabled(true)
            .build());
    copyHeaders(request, apacheRequest);

    BodyPublisherInputStream requestBody = null;
    if (request.bodyPublisher().isPresent()) {
      var publisher = request.bodyPublisher().orElseThrow();
      requestBody = new BodyPublisherInputStream();
      publisher.subscribe(requestBody);
      apacheRequest.setEntity(new InputStreamEntity(requestBody, publisher.contentLength(), null));
    }

    try {
      CloseableHttpResponse response = client.execute(apacheRequest);
      return new ApacheResponse(response);
    } catch (DestinationRejectedException denied) {
      throw new IOException("Outbound destination is not allowed");
    } catch (IOException failure) {
      if (Thread.currentThread().isInterrupted()) {
        Thread.currentThread().interrupt();
        throw new InterruptedException();
      }
      if (causedByTimeout(failure)) {
        throw new HttpTimeoutException("Outbound HTTP request timed out");
      }
      throw new IOException("Outbound HTTP request failed");
    } finally {
      if (requestBody != null) {
        requestBody.close();
      }
    }
  }

  @Override
  public void close() throws IOException {
    client.close();
  }

  private void requireDirectRoute(URI uri) throws IOException {
    List<Proxy> routes;
    try {
      routes = proxySelector.select(uri);
    } catch (RuntimeException failure) {
      throw new IOException("Outbound HTTP route is unavailable");
    }
    if (routes == null
        || routes.size() != 1
        || routes.getFirst() == null
        || routes.getFirst().type() != Proxy.Type.DIRECT) {
      throw new IOException("Outbound HTTP proxy destinations cannot be verified");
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

  private final class DestinationDnsResolver implements DnsResolver {

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
      InetAddress[] addresses = InetAddress.getAllByName(host);
      OutboundDestinationPolicy policy =
          Objects.requireNonNull(policySupplier.get(), "destination policy");
      URI destination;
      try {
        destination = new URI("http", null, host, -1, null, null, null);
      } catch (URISyntaxException invalidHost) {
        throw new UnknownHostException("Outbound destination is invalid");
      }
      if (addresses.length == 0) {
        throw new UnknownHostException("Outbound destination cannot be resolved");
      }
      for (InetAddress address : addresses) {
        if (!policy.allowsResolvedAddress(destination, address)) {
          throw new UnknownHostException("Outbound destination is not allowed");
        }
      }
      return addresses;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
      return host;
    }
  }

  private final class PinnedDirectRoutePlanner implements HttpRoutePlanner {

    private final DnsResolver dnsResolver;

    private PinnedDirectRoutePlanner(DnsResolver dnsResolver) {
      this.dnsResolver = dnsResolver;
    }

    @Override
    public HttpRoute determineRoute(HttpHost target, HttpContext context) {
      InetAddress address;
      try {
        address = dnsResolver.resolve(target.getHostName())[0];
      } catch (UnknownHostException denied) {
        throw new DestinationRejectedException();
      }
      boolean secure = "https".equalsIgnoreCase(target.getSchemeName());
      int port = target.getPort() >= 0 ? target.getPort() : secure ? 443 : 80;
      HttpHost originalName = new HttpHost(target.getSchemeName(), target.getHostName(), port);
      HttpHost pinned = new HttpHost(target.getSchemeName(), address, target.getHostName(), port);
      return new HttpRoute(pinned, originalName, null, secure);
    }
  }

  private static final class DestinationRejectedException extends RuntimeException {

    private DestinationRejectedException() {
      super("Outbound destination is not allowed", null, false, false);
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
    private final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private ByteBuffer current;
    private boolean complete;

    @Override
    public void onSubscribe(Flow.Subscription next) {
      if (!subscription.compareAndSet(null, next)) {
        next.cancel();
      }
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
        if (complete || closed.get()) {
          return -1;
        }
        Flow.Subscription currentSubscription = subscription.get();
        if (currentSubscription == null) {
          throw new IOException("Outbound request body publisher failed");
        }
        currentSubscription.request(1);
        BodySignal signal;
        try {
          signal = signals.take();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IOException("Outbound request body was interrupted");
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
      if (closed.compareAndSet(false, true)) {
        Flow.Subscription currentSubscription = subscription.get();
        if (currentSubscription != null) {
          currentSubscription.cancel();
        }
        signals.offer(BodyEnd.INSTANCE);
      }
    }
  }

  private sealed interface BodySignal permits BodyData, BodyEnd, BodyFailure {}

  private record BodyData(ByteBuffer buffer) implements BodySignal {}

  private enum BodyEnd implements BodySignal {
    INSTANCE
  }

  private enum BodyFailure implements BodySignal {
    INSTANCE
  }
}
