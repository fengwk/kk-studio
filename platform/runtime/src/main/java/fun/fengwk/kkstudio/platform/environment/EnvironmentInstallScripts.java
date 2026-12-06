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

/** Renders checksum-verified binary-only installation and per-card uninstall scripts. */
public final class EnvironmentInstallScripts {
  static final String INSTALLER_BASE =
      "https://raw.githubusercontent.com/fengwk/kk-studio/v%s/scripts/daemon";
  static final String RELEASE_BASE = "https://github.com/fengwk/kk-studio/releases/download/v%s";

  private static final Pattern RELEASE_VERSION = Pattern.compile("[0-9A-Za-z._+-]{1,64}");
  private static final Set<DaemonOperatingSystem> INSTALLABLE =
      Set.of(
          DaemonOperatingSystem.LINUX, DaemonOperatingSystem.MACOS, DaemonOperatingSystem.WINDOWS);
  private static final String UNIX_UNINSTALL = load("environment-install-unix.sh");
  private static final String WINDOWS_UNINSTALL = load("environment-install-windows.ps1");
  private static final String UNIX_BINARY_INSTALL = load("environment-binary-install-unix.sh");
  private static final String WINDOWS_BINARY_INSTALL =
      load("environment-binary-install-windows.ps1");

  private EnvironmentInstallScripts() {}

  /** Install the CLI distribution without binding; binding remains an explicit CLI action. */
  public static String install(
      UUID environmentId,
      String studioOrigin,
      DaemonOperatingSystem operatingSystem,
      String releaseVersion) {
    Objects.requireNonNull(environmentId, "environmentId");
    String version = releaseVersion(releaseVersion);
    String origin = studioOrigin(studioOrigin);
    requireInstallableOperatingSystem(operatingSystem);

    String operatingSystemName =
        operatingSystem == DaemonOperatingSystem.WINDOWS
            ? "windows"
            : operatingSystem == DaemonOperatingSystem.MACOS ? "macos" : "linux";
    boolean windows = operatingSystem == DaemonOperatingSystem.WINDOWS;
    String template = windows ? WINDOWS_BINARY_INSTALL : UNIX_BINARY_INSTALL;
    return template
        .replace("@@VERSION@@", windows ? ps(version) : sh(version))
        .replace("@@RELEASE_OS@@", operatingSystemName)
        .replace("@@BIND_COMMAND@@", bindCommand(origin, environmentId, windows))
        .replace(
            "@@RELEASE_BASE@@",
            windows ? ps(RELEASE_BASE.formatted(version)) : sh(RELEASE_BASE.formatted(version)));
  }

  /** Uninstall affects only the selected Environment service and retains the established script. */
  public static String uninstall(
      UUID environmentId, DaemonOperatingSystem operatingSystem, String releaseVersion) {
    Objects.requireNonNull(environmentId, "environmentId");
    String version = releaseVersion(releaseVersion);
    requireInstallableOperatingSystem(operatingSystem);
    boolean windows = operatingSystem == DaemonOperatingSystem.WINDOWS;
    String action =
        windows
            ? "-Command uninstall -EnvironmentId " + ps(environmentId.toString())
            : "uninstall --env " + sh(environmentId.toString());
    if (windows) {
      return WINDOWS_UNINSTALL.formatted(
          "", ps(INSTALLER_BASE.formatted(version) + "/install.ps1"), action, "");
    }
    return UNIX_UNINSTALL.formatted(
        "", sh(INSTALLER_BASE.formatted(version) + "/install.sh"), action, "");
  }

  private static String bindCommand(String origin, UUID id, boolean windows) {
    URI uri = URI.create(origin);
    boolean trusted = isTrustedStudioOrigin(uri);
    String bindOrigin =
        trusted ? origin : "http://localhost" + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
    String command =
        "Next: run kk-cli daemon bind --studio "
            + (windows ? ps(bindOrigin) : sh(bindOrigin))
            + " --env "
            + (windows ? ps(id.toString()) : sh(id.toString()));
    if (trusted) {
      return printLine(command, windows);
    }
    String lineBreak = windows ? "\n  " : "\n";
    return String.join(
        lineBreak,
        printLine("First binding requires HTTPS or the Studio host's loopback address.", windows),
        printLine(command, windows),
        printLine("For other hosts, use your Studio HTTPS origin.", windows));
  }

  private static String printLine(String text, boolean windows) {
    return windows ? "Write-Host \"" + text + "\"" : "printf '%s\\n' " + sh(text);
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
