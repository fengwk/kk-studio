package fun.fengwk.kkstudio.harness.model.provider.impl.transport;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Narrow blocking send seam shared by discovery and model SSE requests.
 *
 * <p>Implementations return a redirect response unchanged and never follow it.
 */
public interface HttpRequestSender {

  Response send(HttpRequest request, Duration responseHeaderTimeout)
      throws IOException, InterruptedException;

  interface Response extends AutoCloseable {

    int statusCode();

    Map<String, List<String>> headers();

    String firstHeader(String name);

    InputStream body();

    @Override
    void close() throws IOException;
  }
}
