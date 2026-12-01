package fun.fengwk.kkstudio.platform.cluster;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Single-exchange transport for small authenticated cluster HTTP requests.
 *
 * <p>Business clients retain ownership of routes, JSON encoding, status handling, and error
 * mapping. This class signs the canonical path supplied by the caller, bounds response bytes, and
 * applies one deadline across response headers and body. It never retries.
 */
public final class ClusterHttpTransport {

  private final HttpClient httpClient;
  private final ClusterInternalAuthentication authentication;

  public ClusterHttpTransport(HttpClient httpClient, ClusterInternalAuthentication authentication) {
    this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    this.authentication = Objects.requireNonNull(authentication, "authentication");
  }

  /**
   * Sends one signed JSON request. A null body sends no payload; a null timeout waits without a
   * deadline but still allows interruption.
   */
  public Response exchange(
      URI uri,
      String method,
      String path,
      UUID nodeInstanceId,
      byte[] body,
      int maxResponseBytes,
      Duration timeout)
      throws InterruptedException, ExecutionException, TimeoutException {
    HttpRequest.Builder requestBuilder =
        HttpRequest.newBuilder(uri).header("Accept", "application/json");
    if (timeout != null) {
      requestBuilder.timeout(timeout);
    }
    if (body != null) {
      requestBuilder.header("Content-Type", "application/json");
    }
    authentication.sign(method, path, nodeInstanceId).forEach(requestBuilder::header);
    HttpRequest.BodyPublisher publisher =
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(body);
    HttpRequest request = requestBuilder.method(method, publisher).build();

    BoundedBodySubscriber subscriber =
        new BoundedBodySubscriber(
            maxResponseBytes,
            () ->
                new ResponseBodyTooLargeException(
                    "cluster response body exceeds configured limit"));
    Long deadline = timeout == null ? null : System.nanoTime() + timeout.toNanos();
    CompletableFuture<HttpResponse<byte[]>> responseFuture =
        httpClient.sendAsync(request, responseInfo -> subscriber);
    try {
      HttpResponse<byte[]> response = await(responseFuture, deadline);
      byte[] responseBody = await(subscriber.bodyFuture(), deadline);
      return new Response(response.statusCode(), responseBody);
    } finally {
      // Cancelling the exchange also releases requests whose response headers have not arrived yet.
      responseFuture.cancel(true);
      subscriber.cancel();
    }
  }

  /**
   * Resolves a canonical internal path against a bare HTTP(S) origin without changing authority.
   */
  public static URI resolveOrigin(URI origin, String path) {
    String scheme = origin.getScheme();
    if (scheme == null
        || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
        || origin.getHost() == null
        || origin.getUserInfo() != null
        || origin.getQuery() != null
        || origin.getFragment() != null
        || (origin.getPath() != null
            && !origin.getPath().isEmpty()
            && !origin.getPath().equals("/"))) {
      throw new IllegalArgumentException("origin is not a bare HTTP(S) origin");
    }

    URI resolved = origin.resolve(path);
    if (!scheme.equalsIgnoreCase(resolved.getScheme())
        || !origin.getAuthority().equalsIgnoreCase(resolved.getAuthority())
        || !path.equals(resolved.getRawPath())
        || resolved.getRawQuery() != null
        || resolved.getRawFragment() != null) {
      throw new IllegalArgumentException("resolved request path is invalid");
    }
    return resolved;
  }

  private static <T> T await(CompletableFuture<T> future, Long deadline)
      throws TimeoutException, InterruptedException, ExecutionException {
    if (deadline == null) {
      return future.get();
    }
    long remainingNanos = deadline - System.nanoTime();
    if (remainingNanos <= 0) {
      throw new TimeoutException("cluster HTTP exchange deadline exceeded");
    }
    return future.get(remainingNanos, TimeUnit.NANOSECONDS);
  }

  /** The HTTP status and bounded response bytes, without business-level interpretation. */
  public record Response(int statusCode, byte[] body) {}

  /** Marker cause for an exchange whose response body exceeded the configured byte limit. */
  public static final class ResponseBodyTooLargeException extends RuntimeException {

    private ResponseBodyTooLargeException(String message) {
      super(message);
    }
  }
}
