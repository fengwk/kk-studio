package fun.fengwk.kkstudio.platform.plugin.support;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.time.Duration;

/** Studio-managed HTTP transport for server plugins. Redirects are never followed. */
public interface PluginHttpClient {

  /** Checks the current destination without sending a request or authorizing future requests. */
  void validate(URI destination) throws DestinationException;

  /**
   * Sends once with a policy-checked route. The caller must close the response body.
   *
   * @throws RequestNotSentException nothing was sent, so the destination cannot have acted on it
   * @throws IOException any other failure; the destination may have acted on the request
   */
  Response send(HttpRequest request, Duration connectTimeout)
      throws IOException, InterruptedException;

  record Response(int statusCode, HttpHeaders headers, InputStream body) {}

  /** Fixed, safe diagnosis; messages must not contain URLs, headers or remote text. */
  class RequestNotSentException extends IOException {
    public RequestNotSentException(String message) {
      super(message);
    }
  }

  /** The destination is not allowed or cannot be resolved. */
  final class DestinationException extends RequestNotSentException {
    public DestinationException(String message) {
      super(message);
    }
  }
}
