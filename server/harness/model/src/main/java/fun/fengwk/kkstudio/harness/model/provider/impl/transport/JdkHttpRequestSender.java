package fun.fengwk.kkstudio.harness.model.provider.impl.transport;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** JDK-backed send implementation retained for harness/model callers and unit tests. */
public final class JdkHttpRequestSender implements HttpRequestSender {

  private final HttpClient client;

  public JdkHttpRequestSender(HttpClient client) {
    this.client = Objects.requireNonNull(client, "client");
    if (client.followRedirects() != HttpClient.Redirect.NEVER) {
      throw new IllegalArgumentException("HttpClient must be configured with Redirect.NEVER");
    }
  }

  @Override
  public Response send(HttpRequest request, Duration responseHeaderTimeout)
      throws IOException, InterruptedException {
    HttpRequest timed =
        HttpRequest.newBuilder(request, (name, value) -> true)
            .timeout(responseHeaderTimeout)
            .build();
    HttpResponse<InputStream> response =
        client.send(timed, HttpResponse.BodyHandlers.ofInputStream());
    return new JdkResponse(response);
  }

  private record JdkResponse(HttpResponse<InputStream> response) implements Response {

    @Override
    public int statusCode() {
      return response.statusCode();
    }

    @Override
    public Map<String, List<String>> headers() {
      return response.headers().map();
    }

    @Override
    public String firstHeader(String name) {
      return response.headers().firstValue(name).orElse(null);
    }

    @Override
    public InputStream body() {
      return response.body();
    }

    @Override
    public void close() throws IOException {
      response.body().close();
    }
  }
}
