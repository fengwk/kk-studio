package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.util.Locale;
import java.util.UUID;

/** The stateless wrappers delegate installation and uninstallation to versioned installers. */
class EnvironmentInstallScriptsTest {
  private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final String ORIGIN = "https://studio.example.test";
  private static final String RELEASE = "3.0.0";
  private static final String HTTPS_REQUIRED =
      "当前 Studio 地址不是 HTTPS，不能用来连接其他电脑。请通过 HTTPS 打开 Studio 后重新复制安装命令。";

  @Test
  void unixWrapperDownloadsAndRunsTheVersionedInstaller() {
    for (DaemonOperatingSystem os :
        new DaemonOperatingSystem[] {DaemonOperatingSystem.LINUX, DaemonOperatingSystem.MACOS}) {
      String script = EnvironmentInstallScripts.install(ENV_ID, ORIGIN, os, RELEASE);

      assertTrue(
          script.contains(
              "curl -q -fsSL 'https://raw.githubusercontent.com/fengwk/kk-studio/v3.0.0/scripts/daemon/install.sh' -o \"$stage/install.sh\""));
      assertTrue(
          script.contains(
              "bash \"$stage/install.sh\" install --env '"
                  + ENV_ID
                  + "' --version '3.0.0' --studio '"
                  + ORIGIN
                  + "'\n"));
      assertNoEmptyLines(script);
      assertNoBindInstructionsOrCredentials(script);
    }
  }

  @Test
  void windowsWrapperDownloadsAndRunsTheVersionedInstaller() {
    String script =
        EnvironmentInstallScripts.install(ENV_ID, ORIGIN, DaemonOperatingSystem.WINDOWS, RELEASE);

    assertTrue(
        script.contains(
            "Invoke-WebRequest -UseBasicParsing -Uri 'https://raw.githubusercontent.com/fengwk/kk-studio/v3.0.0/scripts/daemon/install.ps1' -OutFile $installer"));
    assertTrue(
        script.contains(
            "-File $installer -Command install -EnvironmentId '"
                + ENV_ID
                + "' -Version '3.0.0' -Studio '"
                + ORIGIN
                + "'\n"));
    assertFalse(script.contains("catch"));
    assertTrue(script.contains("finally {"));
    assertTrue(script.contains("if ($LASTEXITCODE -ne 0) { throw 'Installer failed' }"));
    assertNoEmptyLines(script);
    assertNoBindInstructionsOrCredentials(script);
  }

  @Test
  void trustedLoopbackHttpOriginsArePassedToTheOfficialInstaller() {
    for (String origin :
        new String[] {
          "http://LOCALHOST:3000", "http://127.4.5.6", "http://[::1]", "http://[::ffff:127.0.0.1]"
        }) {
      String unix =
          EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.LINUX, RELEASE);
      String windows =
          EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.WINDOWS, RELEASE);

      assertTrue(unix.contains("--studio '" + origin + "'"));
      assertTrue(windows.contains("-Studio '" + origin + "'"));
    }
  }

  @Test
  void untrustedHttpMakesUnixPrintToStderrAndExitWithoutDownloading() {
    String unix =
        EnvironmentInstallScripts.install(
            ENV_ID, "http://studio.example.test:3000", DaemonOperatingSystem.LINUX, RELEASE);

    assertEquals("printf '%s\\n' '" + HTTPS_REQUIRED + "' >&2\nexit 1\n", unix);
  }

  @Test
  void untrustedHttpMakesWindowsThrowWithoutDownloadingOrExitingTheShell() {
    String windows =
        EnvironmentInstallScripts.install(
            ENV_ID, "http://192.0.2.1", DaemonOperatingSystem.WINDOWS, RELEASE);

    assertEquals("throw '" + HTTPS_REQUIRED + "'\n", windows);
  }

  @Test
  void uninstallKeepsTheExistingPerCardInstallerFlow() {
    String unix =
        EnvironmentInstallScripts.uninstall(ENV_ID, DaemonOperatingSystem.LINUX, RELEASE, false);
    String windows =
        EnvironmentInstallScripts.uninstall(ENV_ID, DaemonOperatingSystem.WINDOWS, RELEASE, false);

    assertTrue(unix.contains("bash \"$stage/install.sh\" uninstall --env '" + ENV_ID + "'\n"));
    assertTrue(unix.contains("/v3.0.0/scripts/daemon/install.sh"));
    assertTrue(
        windows.contains("-File $installer -Command uninstall -EnvironmentId '" + ENV_ID + "'\n"));
    assertTrue(windows.contains("/v3.0.0/scripts/daemon/install.ps1"));
    assertFalse(unix.contains("--delete-card-data"));
    assertFalse(windows.contains("-DeleteCardData"));
    assertNoEmptyLines(unix);
    assertNoEmptyLines(windows);
    assertFalse(windows.contains("catch"));
    assertNoBindInstructionsOrCredentials(unix);
    assertNoBindInstructionsOrCredentials(windows);
  }

  @Test
  void uninstallAppendsDeleteCardDataFlagWhenRequested() {
    String unix =
        EnvironmentInstallScripts.uninstall(ENV_ID, DaemonOperatingSystem.LINUX, RELEASE, true);
    String windows =
        EnvironmentInstallScripts.uninstall(ENV_ID, DaemonOperatingSystem.WINDOWS, RELEASE, true);

    assertTrue(
        unix.contains(
            "bash \"$stage/install.sh\" uninstall --env '" + ENV_ID + "' --delete-card-data\n"));
    assertTrue(
        windows.contains(
            "-File $installer -Command uninstall -EnvironmentId '"
                + ENV_ID
                + "' -DeleteCardData\n"));
    assertNoEmptyLines(unix);
    assertNoEmptyLines(windows);
    assertNoBindInstructionsOrCredentials(unix);
    assertNoBindInstructionsOrCredentials(windows);
  }

  @Test
  void rejectsInvalidOriginReleaseAndOperatingSystem() {
    assertThrows(
        DomainException.class,
        () ->
            EnvironmentInstallScripts.install(
                ENV_ID,
                "https://user:secret@studio.example.test",
                DaemonOperatingSystem.LINUX,
                RELEASE));
    assertThrows(
        DomainException.class,
        () ->
            EnvironmentInstallScripts.install(
                ENV_ID, "https://studio.example.test/path", DaemonOperatingSystem.LINUX, RELEASE));
    assertThrows(
        IllegalStateException.class,
        () ->
            EnvironmentInstallScripts.install(
                ENV_ID, ORIGIN, DaemonOperatingSystem.LINUX, "bad version"));
    assertThrows(
        DomainException.class,
        () ->
            EnvironmentInstallScripts.install(ENV_ID, ORIGIN, DaemonOperatingSystem.WSL, RELEASE));
  }

  private static void assertNoEmptyLines(String script) {
    assertFalse(script.contains("\n\n"));
  }

  private static void assertNoBindInstructionsOrCredentials(String script) {
    String lowerCase = script.toLowerCase(Locale.ROOT);
    assertFalse(lowerCase.contains("kk-cli daemon bind"));
    assertFalse(lowerCase.contains("bind_code"));
    assertFalse(lowerCase.contains("bindcode"));
    assertFalse(lowerCase.contains("token"));
  }
}
