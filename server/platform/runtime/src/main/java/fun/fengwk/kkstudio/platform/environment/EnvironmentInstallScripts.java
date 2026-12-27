package fun.fengwk.kkstudio.platform.environment;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Renders per-Environment wrappers for the official Daemon installer. */
public final class EnvironmentInstallScripts {
  private static final String INSTALLER_BASE =
      "https://raw.githubusercontent.com/fengwk/kk-studio/v%s/scripts/daemon";
  private static final String HTTPS_REQUIRED =
      "当前 Studio 地址不是 HTTPS，不能用来连接其他电脑。请通过 HTTPS 打开 Studio 后重新复制安装命令。";

  private static final Pattern RELEASE_VERSION = Pattern.compile("[0-9A-Za-z._+-]{1,64}");
  private static final Set<DaemonOperatingSystem> INSTALLABLE =
      Set.of(
          DaemonOperatingSystem.LINUX, DaemonOperatingSystem.MACOS, DaemonOperatingSystem.WINDOWS);
  private static final String UNIX_WRAPPER = load("environment-install-unix.sh");
  private static final String WINDOWS_WRAPPER = load("environment-install-windows.ps1");

  private EnvironmentInstallScripts() {}

  /** Install and connect the selected Environment using the official installer. */
  public static String install(
      UUID environmentId,
      String studioOrigin,
      DaemonOperatingSystem operatingSystem,
      String releaseVersion) {
    Objects.requireNonNull(environmentId, "environmentId");
    String version = releaseVersion(releaseVersion);
    String origin = studioOrigin(studioOrigin);
    requireInstallableOperatingSystem(operatingSystem);

    boolean windows = operatingSystem == DaemonOperatingSystem.WINDOWS;
    if (!isTrustedStudioOrigin(URI.create(origin))) {
      return windows
          ? "throw " + ps(HTTPS_REQUIRED) + "\n"
          : "printf '%s\\n' " + sh(HTTPS_REQUIRED) + " >&2\nexit 1\n";
    }
    String action =
        windows
            ? "-Command install -EnvironmentId "
                + ps(environmentId.toString())
                + " -Version "
                + ps(version)
                + " -Studio "
                + ps(origin)
            : "install --env "
                + sh(environmentId.toString())
                + " --version "
                + sh(version)
                + " --studio "
                + sh(origin);
    return renderWrapper(windows, version, action);
  }

  /**
   * Uninstall removes the selected Environment's service, program, and skills directory by default.
   * When {@code deleteCardData} is {@code true}, it removes the entire local card directory.
   */
  public static String uninstall(
      UUID environmentId,
      DaemonOperatingSystem operatingSystem,
      String releaseVersion,
      boolean deleteCardData) {
    Objects.requireNonNull(environmentId, "environmentId");
    String version = releaseVersion(releaseVersion);
    requireInstallableOperatingSystem(operatingSystem);
    boolean windows = operatingSystem == DaemonOperatingSystem.WINDOWS;
    String action =
        windows
            ? "-Command uninstall -EnvironmentId "
                + ps(environmentId.toString())
                + (deleteCardData ? " -DeleteCardData" : "")
            : "uninstall --env "
                + sh(environmentId.toString())
                + (deleteCardData ? " --delete-card-data" : "");
    return renderWrapper(windows, version, action);
  }

  private static String renderWrapper(boolean windows, String version, String action) {
    String base = INSTALLER_BASE.formatted(version);
    return windows
        ? WINDOWS_WRAPPER.formatted(ps(base + "/install.ps1"), action)
        : UNIX_WRAPPER.formatted(sh(base + "/install.sh"), action);
  }

  private static boolean isTrustedStudioOrigin(URI uri) {
    String host = uri.getHost();
    if (host.indexOf('%') >= 0) {
      return false; // kk-cli does not accept scoped IPv6 literals.
    }
    if ("https".equals(uri.getScheme())) {
      return true;
    }
    if ("localhost".equalsIgnoreCase(host)) {
      return true;
    }
    if (host.startsWith("[")) {
      try {
        // URI has already parsed the bracketed host as an IPv6 literal; no DNS lookup.
        return InetAddress.getByName(host).isLoopbackAddress();
      } catch (UnknownHostException invalidLiteral) {
        return false;
      }
    }
    // URI has validated the octet ranges; kk-cli also disallows leading zeroes in IPv4.
    return host.matches("127(?:\\.(?:0|[1-9][0-9]{0,2})){3}");
  }

  static void requireInstallableOperatingSystem(DaemonOperatingSystem operatingSystem) {
    if (operatingSystem == null || !INSTALLABLE.contains(operatingSystem)) {
      throw DomainException.validation(
          "operatingSystem", "operatingSystem must be linux, macos or windows");
    }
  }

  private static String releaseVersion(String value) {
    if (value == null || !RELEASE_VERSION.matcher(value).matches()) {
      throw new IllegalStateException("daemon release version is unavailable");
    }
    return value;
  }

  private static String studioOrigin(String value) {
    if (value == null) {
      throw DomainException.validation("studioOrigin", "studio origin is required");
    }
    try {
      URI uri = new URI(value);
      String scheme = uri.getScheme();
      if (scheme == null
          || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
          || uri.getHost() == null
          || uri.getRawUserInfo() != null
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null
          || (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535))
          || (uri.getRawPath() != null
              && !uri.getRawPath().isEmpty()
              && !uri.getRawPath().equals("/"))) {
        throw new IllegalArgumentException();
      }
      return new URI(
              scheme.toLowerCase(Locale.ROOT), null, uri.getHost(), uri.getPort(), null, null, null)
          .toASCIIString();
    } catch (URISyntaxException | IllegalArgumentException error) {
      throw DomainException.validation("studioOrigin", "studio origin must be an HTTP(S) origin");
    }
  }

  /** POSIX single-quoted literal. */
  static String sh(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  /** PowerShell single-quoted literal. */
  static String ps(String value) {
    return "'" + value.replace("'", "''") + "'";
  }

  private static String load(String name) {
    try (InputStream input =
        EnvironmentInstallScripts.class.getResourceAsStream(
            "/fun/fengwk/kkstudio/platform/environment/service/" + name)) {
      if (input == null) {
        throw new IllegalStateException("missing install command template " + name);
      }
      return new String(input.readAllBytes(), StandardCharsets.UTF_8).strip() + "\n";
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }
}
