package fun.fengwk.kkstudio.plugin.opencli;

import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

/**
 * Isolated transport constructors for OpenCLI tests; production always receives PluginHttpClient.
 */
final class OpenCliHubClientTestFixture {

  private OpenCliHubClientTestFixture() {}

  static OpenCliHubClient client(
      OpenCliSettings settings, ObjectMapper mapper, PluginCredentialAccess credentials) {
    HttpClient httpClient =
        HttpClient.newBuilder()
            .proxy(ProxySelector.getDefault())
            .connectTimeout(
                Duration.ofMillis(
                    Objects.requireNonNull(settings, "settings").connectTimeoutMillis()))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    return new OwnedHttpClientHubClient(settings, mapper, credentials, httpClient);
  }

  static OpenCliHubClient client(
      OpenCliSettings settings,
      ObjectMapper mapper,
      PluginCredentialAccess credentials,
      HttpClient httpClient) {
    Objects.requireNonNull(httpClient, "httpClient");
    return new OpenCliHubClient(settings, mapper, credentials, adapt(httpClient));
  }

  static OpenCliHubClient client(
      OpenCliSettings settings,
      ObjectMapper mapper,
      PluginCredentialAccess credentials,
      PluginHttpClient httpClient) {
    return new OpenCliHubClient(settings, mapper, credentials, httpClient);
  }

  private static PluginHttpClient adapt(HttpClient httpClient) {
    return new PluginHttpClient() {
      @Override
      public Response send(HttpRequest request, Duration connectTimeout)
          throws IOException, InterruptedException {
        HttpResponse<InputStream> response =
            httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        InputStream body = response.body();
        try {
          return new Response(response.statusCode(), response.headers(), body);
        } catch (RuntimeException | Error failure) {
          OpenCliHubTransport.closeAfterFailure(body, failure);
          throw failure;
        }
      }

      @Override
      public void validate(URI destination) {}
    };
  }

  private static final class OwnedHttpClientHubClient extends OpenCliHubClient {

    private final HttpClient ownedClient;

    private OwnedHttpClientHubClient(
        OpenCliSettings settings,
        ObjectMapper mapper,
        PluginCredentialAccess credentials,
        HttpClient ownedClient) {
      super(settings, mapper, credentials, adapt(ownedClient));
      this.ownedClient = ownedClient;
    }

    @Override
    public void close() {
      super.close();
      ownedClient.close();
    }
  }
}
