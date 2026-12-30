package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** The stateless wrappers delegate installation and uninstallation to versioned installers. */
class EnvironmentInstallScriptsTest {
  private static final UUID DEPLOYMENT_ID = UUID.fromString("1b6cee51-4788-44d0-8ace-0be8f039ed61");
  private static final EnvironmentId ENV_ID = EnvironmentId.of(9007199254740993L);
  private static final String SELECTOR = DEPLOYMENT_ID + "." + ENV_ID;
  private static final String ORIGIN = "https://studio.example.test";
  private static final String RELEASE = "3.0.0";
  private static final String HTTPS_REQUIRED =
      "当前 Studio 地址不是 HTTPS，不能用来连接其他电脑。请通过 HTTPS 打开 Studio 后重新复制安装命令。";

  @Test
  void unixWrapperDownloadsAndRunsTheVersionedInstaller() {
    for (DaemonOperatingSystem os :
        new DaemonOperatingSystem[] {DaemonOperatingSystem.LINUX, DaemonOperatingSystem.MACOS}) {
      String script = EnvironmentInstallScripts.install(DEPLOYMENT_ID, ENV_ID, ORIGIN, os, RELEASE);

      assertTrue(
          script.contains(
              "curl -q -fsSL 'https://raw.githubusercontent.com/fengwk/kk-studio/v3.0.0/scripts/daemon/install.sh' -o \"$stage/install.sh\""));
      assertTrue(
          script.contains(
              "bash \"$stage/install.sh\" install --env \"$selector\" --version '3.0.0' --studio '"
                  + ORIGIN
                  + "'\n"));
      assertTrue(script.contains("selector='" + SELECTOR + "'\n"));
      assertNoEmptyLines(script);
      assertNoBindInstructionsOrCredentials(script);
    }
  }

  @Test
  void windowsWrapperDownloadsAndRunsTheVersionedInstaller() {
    String script =
        EnvironmentInstallScripts.install(
            DEPLOYMENT_ID, ENV_ID, ORIGIN, DaemonOperatingSystem.WINDOWS, RELEASE);

    assertTrue(
        script.contains(
            "Invoke-WebRequest -UseBasicParsing -Uri 'https://raw.githubusercontent.com/fengwk/kk-studio/v3.0.0/scripts/daemon/install.ps1' -OutFile $installer"));
    assertTrue(script.contains("$selector = '" + SELECTOR + "'\n"));
    assertTrue(script.indexOf("if ($Env -cne $selector)") >= 0);
    assertTrue(script.indexOf("if ($Env -cne $selector)") < script.indexOf("$stage ="));
    assertTrue(
        script.contains(
            "-File $installer -Command install -Env $selector -Version '3.0.0' -Studio '"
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
          EnvironmentInstallScripts.install(
              DEPLOYMENT_ID, ENV_ID, origin, DaemonOperatingSystem.LINUX, RELEASE);
      String windows =
          EnvironmentInstallScripts.install(
              DEPLOYMENT_ID, ENV_ID, origin, DaemonOperatingSystem.WINDOWS, RELEASE);

      assertTrue(unix.contains("--studio '" + origin + "'"));
      assertTrue(windows.contains("-Studio '" + origin + "'"));
    }
  }

  @Test
  void untrustedHttpMakesUnixPrintToStderrAndExitWithoutDownloading() {
    String unix =
        EnvironmentInstallScripts.install(
            DEPLOYMENT_ID,
            ENV_ID,
            "http://studio.example.test:3000",
            DaemonOperatingSystem.LINUX,
            RELEASE);

    assertEquals("printf '%s\\n' '" + HTTPS_REQUIRED + "' >&2\nexit 1\n", unix);
  }

  @Test
  void untrustedHttpMakesWindowsThrowWithoutDownloadingOrExitingTheShell() {
    String windows =
        EnvironmentInstallScripts.install(
            DEPLOYMENT_ID, ENV_ID, "http://192.0.2.1", DaemonOperatingSystem.WINDOWS, RELEASE);

    assertEquals("throw '" + HTTPS_REQUIRED + "'\n", windows);
  }

  @Test
  void uninstallKeepsTheExistingPerCardInstallerFlow() {
    String unix =
        EnvironmentInstallScripts.uninstall(
            DEPLOYMENT_ID, ENV_ID, DaemonOperatingSystem.LINUX, RELEASE, false);
    String windows =
        EnvironmentInstallScripts.uninstall(
            DEPLOYMENT_ID, ENV_ID, DaemonOperatingSystem.WINDOWS, RELEASE, false);

    assertTrue(unix.contains("selector='" + SELECTOR + "'\n"));
    assertTrue(unix.contains("bash \"$stage/install.sh\" uninstall --env \"$selector\"\n"));
    assertTrue(unix.contains("/v3.0.0/scripts/daemon/install.sh"));
    assertTrue(windows.contains("$selector = '" + SELECTOR + "'\n"));
    assertTrue(windows.contains("-File $installer -Command uninstall -Env $selector\n"));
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
        EnvironmentInstallScripts.uninstall(
            DEPLOYMENT_ID, ENV_ID, DaemonOperatingSystem.LINUX, RELEASE, true);
    String windows =
        EnvironmentInstallScripts.uninstall(
            DEPLOYMENT_ID, ENV_ID, DaemonOperatingSystem.WINDOWS, RELEASE, true);

    assertTrue(
        unix.contains(
            "bash \"$stage/install.sh\" uninstall --env \"$selector\" --delete-card-data\n"));
    assertTrue(
        windows.contains("-File $installer -Command uninstall -Env $selector -DeleteCardData\n"));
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
                DEPLOYMENT_ID,
                ENV_ID,
                "https://user:secret@studio.example.test",
                DaemonOperatingSystem.LINUX,
                RELEASE));
    assertThrows(
        DomainException.class,
        () ->
            EnvironmentInstallScripts.install(
                DEPLOYMENT_ID,
                ENV_ID,
                "https://studio.example.test/path",
                DaemonOperatingSystem.LINUX,
                RELEASE));
    assertThrows(
        IllegalStateException.class,
        () ->
            EnvironmentInstallScripts.install(
                DEPLOYMENT_ID, ENV_ID, ORIGIN, DaemonOperatingSystem.LINUX, "bad version"));
    assertThrows(
        DomainException.class,
        () ->
            EnvironmentInstallScripts.install(
                DEPLOYMENT_ID, ENV_ID, ORIGIN, DaemonOperatingSystem.WSL, RELEASE));
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void unixWrapperChecksThePinnedCardBeforeDownloadAndPassesItToTheInstaller(@TempDir Path root)
      throws Exception {
    Path curl = root.resolve("curl");
    // Replace curl only; the actual wrapper stages the installer, forwards argv and cleans up.
    Files.writeString(
        curl,
        """
        #!/bin/bash
        set -eu
        touch curl-called
        [[ $# == 5 && $1 == -q && $2 == -fsSL && $4 == -o ]]
        printf '%s\\n' 'printf "%s\\n" "$@"' > "$5"
        """);
    assertTrue(curl.toFile().setExecutable(true));

    for (boolean install : List.of(true, false)) {
      String script =
          install
              ? EnvironmentInstallScripts.install(
                  DEPLOYMENT_ID, ENV_ID, ORIGIN, DaemonOperatingSystem.LINUX, RELEASE)
              : EnvironmentInstallScripts.uninstall(
                  DEPLOYMENT_ID, ENV_ID, DaemonOperatingSystem.LINUX, RELEASE, true);
      for (List<String> invalid :
          List.of(
              List.<String>of(),
              List.of("--env", ENV_ID.toString()),
              List.of("--env", "bc2c6ec3-e971-44b2-9fca-a1c641573577." + ENV_ID),
              List.of("--env", DEPLOYMENT_ID + ".9007199254740992"))) {
        Process process = runUnixWrapper(root, script, invalid);
        assertEquals(1, process.exitValue());
        assertEquals(
            "", new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertTrue(
            new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8)
                .contains("Card selector mismatch"));
      }
      assertFalse(Files.exists(root.resolve("curl-called")));
      Process process = runUnixWrapper(root, script, List.of("--env", SELECTOR));
      assertEquals(0, process.exitValue());
      Files.delete(root.resolve("curl-called"));
      assertEquals(
          install
              ? List.of("install", "--env", SELECTOR, "--version", RELEASE, "--studio", ORIGIN)
              : List.of("uninstall", "--env", SELECTOR, "--delete-card-data"),
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
              .lines()
              .toList());
    }
  }

  private static Process runUnixWrapper(Path root, String script, List<String> args)
      throws Exception {
    List<String> command = new ArrayList<>(List.of("bash", "-s", "--"));
    command.addAll(args);
    ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
    builder.environment().put("PATH", root + ":" + System.getenv("PATH"));
    builder.environment().put("TMPDIR", root.toString());
    Process process = builder.start();
    try (var input = process.getOutputStream()) {
      input.write(script.getBytes(StandardCharsets.UTF_8));
    }
    if (!process.waitFor(10, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("installer wrapper did not exit");
    }
    return process;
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
