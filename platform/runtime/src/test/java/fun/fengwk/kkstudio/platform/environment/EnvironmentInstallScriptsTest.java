package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.util.UUID;

/**
 * Generated installers fetch and verify the CLI distribution, then leave binding as an explicit
 * action.
 */
class EnvironmentInstallScriptsTest {
  private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final String ORIGIN = "https://studio.example.test";
  private static final String RELEASE = "3.0.0";

  @Test
  void unixInstallerVerifiesReleaseAndInstallsOnlyBinaryIntoUserPath() {
    String command =
        EnvironmentInstallScripts.install(ENV_ID, ORIGIN, DaemonOperatingSystem.LINUX, RELEASE);

    assertTrue(command.contains("releases/download/v3.0.0"));
    assertTrue(command.contains("$RELEASE_BASE/$ASSET.sha256"));
    assertTrue(command.contains("sha256sum"));
    assertTrue(command.contains("shasum -a 256"));
    assertTrue(command.contains("tar -xzf \"$stage/release.tar.gz\" -C \"$install_tmp\""));
    assertTrue(command.contains("$HOME/.local/bin"));
    assertTrue(command.contains("$HOME/.local/lib/kk-cli"));
    assertTrue(command.contains("$bin_dir/kk-cli"));
    assertTrue(command.contains("ln -s \"$install_dir/kk-cli\""));
    assertTrue(command.contains("kk-cli $VERSION"));
    assertTrue(command.contains("Next: run kk-cli daemon bind --studio"));
    assertTrue(command.contains(ORIGIN));
    assertTrue(command.contains(ENV_ID.toString()));
    assertFalse(command.contains("install.sh"));
    assertFalse(command.contains("daemon.json"));
    assertFalse(command.contains("daemon.token"));
    assertFalse(command.contains("systemctl"));
    assertFalse(command.contains("launchctl"));
  }

  @Test
  void windowsInstallerVerifiesReleaseAndAddsBinaryDirectoryToUserPath() {
    String command =
        EnvironmentInstallScripts.install(ENV_ID, ORIGIN, DaemonOperatingSystem.WINDOWS, RELEASE);

    assertTrue(command.contains("Get-FileHash -LiteralPath $archive -Algorithm SHA256"));
    assertTrue(command.contains("kk-cli-v$version-windows-amd64.tar.gz"));
    assertTrue(command.contains("kk-cli.exe"));
    assertTrue(command.contains("Programs\\kk-cli"));
    assertTrue(command.contains("runtime\\code-server\\out\\node\\entry.js"));
    assertTrue(command.contains("SetEnvironmentVariable('Path'"));
    assertTrue(command.contains("kk-cli daemon bind --studio"));
    assertTrue(command.contains(ORIGIN));
    assertTrue(command.contains(ENV_ID.toString()));
    assertFalse(command.contains("install.ps1"));
    assertFalse(command.contains("daemon.json"));
    assertFalse(command.contains("daemon.token"));
    assertFalse(command.contains("Register-ScheduledTask"));
  }

  @Test
  void trustedLoopbackHttpOriginsKeepTheDirectBindingGuidance() {
    for (String origin :
        new String[] {
          "http://LOCALHOST:3000", "http://127.4.5.6", "http://[::1]", "http://[::ffff:127.0.0.1]"
        }) {
      String unix =
          EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.LINUX, RELEASE);
      String windows =
          EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.WINDOWS, RELEASE);

      assertTrue(unix.contains("Next: run kk-cli daemon bind --studio"));
      assertTrue(unix.contains(origin));
      assertFalse(unix.contains("First binding requires HTTPS"));
      assertTrue(windows.contains("Next: run kk-cli daemon bind --studio"));
      assertTrue(windows.contains(origin));
      assertFalse(windows.contains("First binding requires HTTPS"));
    }
  }

  @Test
  void untrustedHttpOriginsGuideBothInstallersToSameHostLoopback() {
    String origin = "http://studio.example.test:3000";
    String unix =
        EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.LINUX, RELEASE);
    String windows =
        EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.WINDOWS, RELEASE);

    assertTrue(unix.contains("First binding requires HTTPS or the Studio host"));
    assertTrue(
        unix.contains(
            "--studio '\\''http://localhost:3000'\\'' --env '\\''" + ENV_ID + "'\\'''\n"));
    assertTrue(unix.contains("For other hosts, use your Studio HTTPS origin."));
    assertTrue(
        windows.contains("First binding requires HTTPS or the Studio host's loopback address."));
    assertTrue(windows.contains("--studio 'http://localhost:3000' --env '" + ENV_ID + "'\"\n"));
    assertTrue(windows.contains("For other hosts, use your Studio HTTPS origin."));
    assertFalse(unix.contains(origin));
    assertFalse(windows.contains("--studio '" + origin + "'"));
  }

  @Test
  void untrustedHttpWithoutPortUsesBareLocalhostFallback() {
    String origin = "http://studio.example.test";
    String unix =
        EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.LINUX, RELEASE);
    String windows =
        EnvironmentInstallScripts.install(ENV_ID, origin, DaemonOperatingSystem.WINDOWS, RELEASE);

    assertTrue(unix.contains("http://localhost"));
    assertTrue(windows.contains("--studio 'http://localhost'"));
    assertFalse(unix.contains("http://localhost:"));
    assertFalse(windows.contains("http://localhost:"));
  }

  @Test
  void uninstallKeepsTheExistingPerCardInstallerFlow() {
    String command =
        EnvironmentInstallScripts.uninstall(ENV_ID, DaemonOperatingSystem.LINUX, RELEASE);

    assertTrue(command.contains("uninstall --env '" + ENV_ID + "'"));
    assertTrue(command.contains("/v3.0.0/scripts/daemon/install.sh"));
    assertFalse(command.contains("kk-cli daemon bind"));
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
}
