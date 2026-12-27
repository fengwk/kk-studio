package fun.fengwk.kkstudio.plugin.opencli;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubException.Kind;

import java.time.Duration;
import java.util.Objects;

/** OpenCLI Hub 只读连接检查客户端。 */
class OpenCliHubClient implements AutoCloseable {

  private final OpenCliSettings settings;
  private final OpenCliHubTransport transport;
  private volatile boolean closed;

  OpenCliHubClient(
      OpenCliSettings settings, PluginCredentialAccess credentials, PluginHttpClient httpClient) {

    this.settings = Objects.requireNonNull(settings, "settings");
    this.transport = new OpenCliHubTransport(credentials, httpClient, settings);
  }

  @Override
  public void close() {
    closed = true;
  }

  void probeConnection() {
    if (closed) {
      throw new OpenCliHubException(Kind.DISABLED, "OpenCLI Hub client is closed");
    }
    if (!settings.enabled()) {
      throw new OpenCliHubException(Kind.DISABLED, "OpenCLI Hub integration is disabled");
    }
    JsonNode data = transport.probe(Duration.ofMillis(settings.requestTimeoutMillis()));
    if (!data.isArray()) {
      throw OpenCliHubProtocol.malformed("resources dates data must be an array");
    }
  }
}
