package fun.fengwk.kkstudio.platform.configsync;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncPlan.PluginImport;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Preflight checks portable Provider destinations and enabled plugin destinations without sending
 * requests.
 */
@Component
public final class ConfigSyncOutboundValidation {

  private static final String RESOURCE = "config_sync";
  private static final String COMFYUI_PLUGIN_ID = "comfyui";
  private static final String OPENCLI_PLUGIN_ID = "opencli";

  private final SystemSettingsSnapshot settingsSnapshot;
  private final PluginHttpClient pluginHttpClient;

  public ConfigSyncOutboundValidation(
      SystemSettingsSnapshot settingsSnapshot, PluginHttpClient pluginHttpClient) {
    this.settingsSnapshot = settingsSnapshot;
    this.pluginHttpClient = pluginHttpClient;
  }

  /**
   * Check imported Provider URIs and enabled plugin destinations without performing HTTP requests.
   */
  public void validate(ConfigSyncPlan plan) {
    OutboundDestinationPolicy policy =
        new OutboundDestinationPolicy(
            settingsSnapshot.get().backendNetwork().allowedPrivateDestinations());
    for (ConfigSyncParser.ProviderSpec provider : plan.providers()) {
      validateProvider(provider, policy);
    }
    for (PluginImport plugin : plan.plugins()) {
      if (hasConfigurableOutboundDestination(plugin.pluginId())) {
        JsonNode values = JsonValues.readTree(plugin.valuesJson());
        URI uri = portableUrl(values.path("baseUrl").asText(null));
        if (values.path("enabled").asBoolean()
            && OPENCLI_PLUGIN_ID.equals(plugin.pluginId())
            && uri == null) {
          throw DomainException.validation(RESOURCE, "enabled OpenCLI settings require a base URL");
        }
        if (values.path("enabled").asBoolean() && uri != null) {
          try {
            pluginHttpClient.validate(uri);
          } catch (PluginHttpClient.DestinationException error) {
            throw DomainException.validation(
                RESOURCE, plugin.pluginId() + ": " + error.getMessage());
          }
        }
      }
    }
  }

  private static void validateProvider(
      ConfigSyncParser.ProviderSpec provider, OutboundDestinationPolicy policy) {
    String baseUrl = provider.properties().getBaseUrl();
    if (baseUrl == null) {
      return;
    }
    URI uri = portableUrl(baseUrl);
    try {
      String host = uri.getHost();
      InetAddress literal = parseIpLiteral(isLocalhost(host) ? "127.0.0.1" : host);
      if (literal != null && !policy.allowsResolvedAddress(uri, literal)) {
        throw new IllegalArgumentException("private destination is not allowed");
      }
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(
          RESOURCE, "provider destination is not allowed: " + provider.name());
    }
  }

  static boolean hasConfigurableOutboundDestination(String pluginId) {
    return COMFYUI_PLUGIN_ID.equals(pluginId) || OPENCLI_PLUGIN_ID.equals(pluginId);
  }

  static URI portableUrl(String value) {
    if (value == null) {
      return null;
    }
    try {
      URI uri = URI.create(value);
      OutboundDestinationPolicy.validateUri(uri);
      if (uri.getRawQuery() == null) {
        return uri;
      }
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, "config contains a non-portable URL");
    }
    throw DomainException.validation(RESOURCE, "config contains a non-portable URL");
  }

  private static boolean isLocalhost(String host) {
    String normalized = host.toLowerCase(Locale.ROOT);
    while (normalized.endsWith(".")) {
      normalized = normalized.substring(0, normalized.length() - 1);
    }
    return normalized.equals("localhost") || normalized.endsWith(".localhost");
  }

  /**
   * Parse only syntactically explicit address literals; ordinary hostnames are never resolved here.
   */
  private static InetAddress parseIpLiteral(String host) {
    String literal = host;
    if (literal.startsWith("[") && literal.endsWith("]")) {
      literal = literal.substring(1, literal.length() - 1);
    }
    if (literal.indexOf(':') >= 0) {
      if (literal.indexOf('%') >= 0) {
        throw new IllegalArgumentException("scoped addresses are not allowed");
      }
      try {
        return InetAddress.getByName(literal);
      } catch (UnknownHostException invalid) {
        throw new IllegalArgumentException("invalid address literal");
      }
    }
    if (!literal.matches("[0-9.]+")) {
      return null;
    }
    String[] octets = literal.split("\\.", -1);
    if (octets.length != 4) {
      throw new IllegalArgumentException("invalid IPv4 literal");
    }
    byte[] bytes = new byte[4];
    for (int index = 0; index < octets.length; index++) {
      if (octets[index].isEmpty()
          || (octets[index].length() > 1 && octets[index].startsWith("0"))) {
        throw new IllegalArgumentException("invalid IPv4 literal");
      }
      try {
        int value = Integer.parseInt(octets[index]);
        if (value > 255) {
          throw new IllegalArgumentException("invalid IPv4 literal");
        }
        bytes[index] = (byte) value;
      } catch (NumberFormatException invalid) {
        throw new IllegalArgumentException("invalid IPv4 literal");
      }
    }
    try {
      return InetAddress.getByAddress(bytes);
    } catch (UnknownHostException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
