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

  /** Sends once with a policy-checked route. The caller must close the response body. */
  Response send(HttpRequest request, Duration connectTimeout)
      throws IOException, InterruptedException;

  record Response(int statusCode, HttpHeaders headers, InputStream body) {}

  /** Safe configuration failure for the host to report without exposing arbitrary plugin errors. */
  final class DestinationConfigurationException extends IllegalArgumentException {
    public DestinationConfigurationException(String pluginName, DestinationException failure) {
      super(pluginName + " baseUrl rejected by outbound policy: " + failure.getMessage());
    }
  }

  /** Fixed, safe diagnosis; messages must not contain URLs, headers or remote text. */
  final class DestinationException extends IOException {
    public DestinationException(String message) {
      super(message);
    }
  }
}
