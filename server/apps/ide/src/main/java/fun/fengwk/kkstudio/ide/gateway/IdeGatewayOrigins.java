package fun.fengwk.kkstudio.ide.gateway;

import com.google.common.net.InternetDomainName;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Resolves the configured IDE origin against the servlet's trusted effective Studio origin. */
@Component
public final class IdeGatewayOrigins {

  private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");
  private static final JsonMapper MANIFEST_MAPPER = JsonMapper.builder().build();

  private final String configuredOrigin;
  private final String staticBase;

  public IdeGatewayOrigins(@Value("${kk-studio.ide.origin:}") String configuredOrigin) {
    this.configuredOrigin = normalizeConfiguredOrigin(configuredOrigin);
    this.staticBase = readStaticBase();
  }

  /**
   * Returns the effective request origin; forwarded headers are trusted only by the servlet
   * boundary.
   */
  public static String requestOrigin(HttpServletRequest request) {
    Objects.requireNonNull(request, "request");
    String scheme = request.getScheme();
    String host = request.getServerName();
    int port = request.getServerPort();
    if (scheme == null || host == null || port < 1 || port > 65535) {
      return null;
    }
    String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
    if (!"http".equals(normalizedScheme) && !"https".equals(normalizedScheme)) {
      return null;
    }
    String normalizedHost = normalizeHost(host);
    return normalizedHost == null ? null : origin(normalizedScheme, normalizedHost, port);
  }

  /** Returns the configured IDE origin if it is allowed for this effective Studio origin. */
  public String ideOrigin(HttpServletRequest studioRequest) {
    String studioOrigin = requestOrigin(studioRequest);
    if (configuredOrigin == null || studioOrigin == null) {
      return null;
    }
    URI studio = URI.create(studioOrigin);
    URI ide = URI.create(configuredOrigin);
    if ("https".equals(studio.getScheme())) {
      if (!"https".equals(ide.getScheme())
          || studio.getHost().equalsIgnoreCase(ide.getHost())
          || !sameSite(studio.getHost(), ide.getHost())) {
        return null;
      }
      return configuredOrigin;
    }
    if (!"http".equals(ide.getScheme())
        || !studio.getHost().equalsIgnoreCase(ide.getHost())
        || effectivePort(studio) == effectivePort(ide)
        || !isLanHost(studio.getHost())) {
      return null;
    }
    return configuredOrigin;
  }

  /** Returns the normalized configured origin, or {@code null} when unset or malformed. */
  public String configuredOrigin() {
    return configuredOrigin;
  }

  /**
   * Returns the version-pinned IDE asset base, or {@code null} if the managed-runtime manifest is
   * absent or invalid.
   */
  public String staticBase() {
    return staticBase;
  }

  private static String normalizeConfiguredOrigin(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      URI uri = new URI(value.trim());
      String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
      String host = normalizeHost(uri.getHost());
      int port = uri.getPort();
      if ((!"http".equals(scheme) && !"https".equals(scheme))
          || host == null
          || uri.getRawAuthority() == null
          || uri.getRawAuthority().endsWith(":")
          || uri.getRawUserInfo() != null
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null
          || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
          || port == 0
          || port < -1
          || port > 65535) {
        return null;
      }
      return origin(scheme, host, port == -1 ? defaultPort(scheme) : port);
    } catch (URISyntaxException | IllegalArgumentException error) {
      return null;
    }
  }

  private static String readStaticBase() {
    ClassPathResource manifest = new ClassPathResource("kk-studio-managed-runtime.json");
    if (!manifest.exists() || !manifest.isReadable()) {
      return null;
    }
    try (var input = manifest.getInputStream()) {
      JsonNode document = MANIFEST_MAPPER.readTree(input);
      JsonNode versionNode = document == null ? null : document.get("codeServerVersion");
      if (versionNode == null || !versionNode.isString()) {
        return null;
      }
      String version = versionNode.asString();
      if (!VERSION.matcher(version).matches()) {
        return null;
      }
      return "/ide-static/" + version;
    } catch (IOException error) {
      return null;
    }
  }

  private static String normalizeHost(String host) {
    if (host == null || host.isBlank() || host.endsWith(".")) {
      return null;
    }
    String normalized = host.toLowerCase(Locale.ROOT);
    if (normalized.startsWith("[") && normalized.endsWith("]")) {
      normalized = normalized.substring(1, normalized.length() - 1);
    }
    if (normalized.indexOf(':') >= 0) {
      if (!normalized.matches("[0-9a-f:.]+")) {
        return null;
      }
      try {
        InetAddress address = InetAddress.getByName(normalized);
        return address instanceof Inet6Address ? address.getHostAddress() : null;
      } catch (UnknownHostException error) {
        return null;
      }
    }
    if (normalized.length() > 253) {
      return null;
    }
    for (String label : normalized.split("\\.", -1)) {
      if (label.length() > 63 || !label.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) {
        return null;
      }
    }
    return normalized;
  }

  private static String origin(String scheme, String host, int port) {
    String authorityHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
    int defaultPort = defaultPort(scheme);
    return scheme + "://" + authorityHost + (port == defaultPort ? "" : ":" + port);
  }

  private static int effectivePort(URI uri) {
    return uri.getPort() == -1 ? defaultPort(uri.getScheme()) : uri.getPort();
  }

  private static int defaultPort(String scheme) {
    return "https".equals(scheme) ? 443 : 80;
  }

  private static boolean sameSite(String studioHost, String ideHost) {
    try {
      return InternetDomainName.from(studioHost)
          .topPrivateDomain()
          .equals(InternetDomainName.from(ideHost).topPrivateDomain());
    } catch (IllegalArgumentException | IllegalStateException invalidDomain) {
      return false;
    }
  }

  private static boolean isLanHost(String host) {
    if ("localhost".equals(host)
        || !host.contains(".")
        || host.endsWith(".localhost")
        || host.endsWith(".local")
        || host.endsWith(".lan")
        || host.endsWith(".home")
        || host.endsWith(".internal")) {
      return true;
    }
    if (!(host.indexOf(':') >= 0 || host.matches("[0-9.]+"))) {
      return false;
    }
    try {
      InetAddress address = InetAddress.getByName(host);
      return address.isLoopbackAddress()
          || address.isLinkLocalAddress()
          || address.isSiteLocalAddress();
    } catch (UnknownHostException error) {
      return false;
    }
  }
}
