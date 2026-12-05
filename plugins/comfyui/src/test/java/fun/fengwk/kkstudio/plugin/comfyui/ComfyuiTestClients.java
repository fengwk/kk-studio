package fun.fengwk.kkstudio.plugin.comfyui;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** JDK transport fixture for protocol tests; production code receives only the host HTTP client. */
final class ComfyuiTestClients {

  private static final ThreadLocal<List<HttpClient>> CLIENTS =
      ThreadLocal.withInitial(ArrayList::new);

  private ComfyuiTestClients() {}

  static StandardComfyuiClient testClient(
      String baseUrl,
      ComfyuiSettings.AuthMode authMode,
      Duration connectTimeout,
      Duration requestTimeout,
      ObjectMapper mapper,
      PluginCredentialAccess credentialAccess) {
    HttpClient httpClient =
        HttpClient.newBuilder()
            .proxy(ProxySelector.getDefault())
            .connectTimeout(ComfyuiHttpTransport.requirePositive(connectTimeout, "connectTimeout"))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    try {
      StandardComfyuiClient client =
          new StandardComfyuiClient(
              baseUrl,
              authMode,
              connectTimeout,
              requestTimeout,
              mapper,
              credentialAccess,
              adapt(httpClient));
      CLIENTS.get().add(httpClient);
      return client;
    } catch (RuntimeException | Error failure) {
      httpClient.close();
      throw failure;
    }
  }

  static StandardComfyuiClient testClient(
      String baseUrl,
      ComfyuiSettings.AuthMode authMode,
      Duration connectTimeout,
      Duration requestTimeout,
      ObjectMapper mapper,
      PluginCredentialAccess credentialAccess,
      PluginHttpClient httpClient) {
    return new StandardComfyuiClient(
        baseUrl, authMode, connectTimeout, requestTimeout, mapper, credentialAccess, httpClient);
  }

  static StandardComfyuiClient testClient(
      String baseUrl,
      ComfyuiSettings.AuthMode authMode,
      Duration requestTimeout,
      ObjectMapper mapper,
      PluginCredentialAccess credentialAccess,
      HttpClient httpClient) {
    return new StandardComfyuiClient(
        baseUrl,
        authMode,
        requestTimeout,
        requestTimeout,
        mapper,
        credentialAccess,
        adapt(httpClient));
  }

  static void closeTestClients() {
    List<HttpClient> clients = CLIENTS.get();
    CLIENTS.remove();
    for (HttpClient client : clients) {
      client.close();
    }
  }

  private static PluginHttpClient adapt(HttpClient httpClient) {
    Objects.requireNonNull(httpClient, "httpClient");
    return new PluginHttpClient() {
      @Override
      public void validate(URI uri) {}

      @Override
      public Response send(HttpRequest request, Duration connectTimeout)
          throws IOException, InterruptedException {
        HttpResponse<InputStream> response =
            httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        InputStream body = response.body();
        try {
          return new Response(response.statusCode(), response.headers(), body);
        } catch (RuntimeException | Error failure) {
          releaseBody(body, failure);
          throw failure;
        }
      }
    };
  }

  private static void releaseBody(InputStream body, Throwable failure) {
    try {
      body.close();
    } catch (Error cleanup) {
      if (cleanup != failure) {
        failure.addSuppressed(cleanup);
      }
    } catch (Exception cleanup) {
      if (cleanup != failure) {
        failure.addSuppressed(cleanup);
      }
    }
  }
}
