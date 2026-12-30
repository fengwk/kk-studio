package fun.fengwk.kkstudio.web.events;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Two Studio deployments share one local card store, not an Environment identity. */
class DaemonCardDeploymentIsolationIntegrationTest extends IsolatedDeploymentTestSupport {
  private static final EnvironmentId ID = EnvironmentId.of(9_007_199_254_740_993L);
  private static final String NAME = "shared-worker";

  @TempDir Path home;
  private Path binary;
  private Path cardRoot;

  @Test
  void sameNameAndNumberRequireQualifiedSelectorsAndRunIndependently() throws Exception {
    String executable =
        System.getProperty("os.name").startsWith("Windows") ? "kk-cli.exe" : "kk-cli";
    binary = DaemonBinary.build(DaemonBinary.repositoryRoot(), home.resolve(executable));
    cardRoot = home.resolve("store/cards");
    try (var second = startDeployment()) {
      String a = bind(first);
      String b = bind(second);
      assertNotEquals(a, b);
      assertTrue(Files.isDirectory(cardRoot.resolve(a)));
      assertTrue(Files.isDirectory(cardRoot.resolve(b)));
      check(NAME, true);
      check(ID.toString(), true);
      check(a, false);
      check(b, false);

      var hostsA = first.getBean(EnvironmentHostQueries.class);
      var hostsB = second.getBean(EnvironmentHostQueries.class);
      // Start B alone first so even a swap of the two cards cannot satisfy the assertions.
      try (var daemonB = start(b)) {
        HostStamp generationB = daemonB.awaitReady(hostsB);
        assertTrue(hostsA.ready(ID).isEmpty());
        try (var daemonA = start(a)) {
          HostStamp generationA = daemonA.awaitReady(hostsA);
          assertNotEquals(generationA.daemonInstanceId(), generationB.daemonInstanceId());
          hostsB.requireCurrent(generationB);
          assertTrue(daemonA.process().isAlive() && daemonB.process().isAlive());
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> hostsA.ready(ID).isEmpty());
        // A fresh directory requires an actual host round trip, not just an unexpired READY row.
        Path probe = Files.createDirectory(home.resolve("after-stop"));
        assertTrue(hostsB.directory(generationB, probe.toString(), DirectoryUse.SESSION_CREATE));
        hostsB.requireCurrent(generationB);
        assertTrue(daemonB.process().isAlive());
      }
      await().atMost(Duration.ofSeconds(30)).until(() -> hostsB.ready(ID).isEmpty());
    }
  }

  private String bind(ServletWebServerApplicationContext studio) throws Exception {
    var jdbc = studio.getBean(JdbcTemplate.class);
    Long owner = WebAccountTestFixture.adminUserId(jdbc);
    // Seed only the unbound server row; the production CLI must redeem the code and write the card.
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, ?, '{}')",
        ID.value(),
        owner,
        NAME);
    String selector = studio.getBean(StudioNoiseKeys.class).deploymentId() + "." + ID;
    String origin = "http://127.0.0.1:" + studio.getWebServer().getPort();
    String code = studio.getBean(EnvironmentService.class).issueBindCode(owner, ID, 0).getCode();
    try (var binding =
        new Command(command("bind", "--studio", origin, "--env", selector).start())) {
      try (var input = binding.process().getOutputStream()) {
        input.write((code + "\n").getBytes(StandardCharsets.UTF_8));
      }
      assertEquals(0, binding.exitCode(), "kk-cli daemon bind failed");
    }
    return selector;
  }

  private void check(String selector, boolean ambiguous) throws Exception {
    var builder = command("check", selector).redirectError(Redirect.PIPE);
    try (var check = new Command(builder.start())) {
      assertEquals(ambiguous ? 1 : 0, check.exitCode(), "unexpected daemon check result");
      if (ambiguous) {
        String error = check.process().errorReader(StandardCharsets.UTF_8).readLine();
        assertTrue(
            error != null
                && error.contains(
                    "environment card selector is ambiguous; use deploymentId.environmentId"),
            "bare selector must be rejected as ambiguous, not missing or invalid");
      }
    }
  }

  private Command start(String selector) throws IOException {
    return new Command(command("start", selector).start());
  }

  private ProcessBuilder command(String... args) {
    var builder = new ProcessBuilder(binary.toString(), "daemon").directory(home.toFile());
    builder.command().addAll(List.of(args));
    builder.command().addAll(List.of("--card-root", cardRoot.toString()));
    var env = builder.environment();
    env.keySet().retainAll(List.of("PATH", "SystemRoot", "PATHEXT", "GOMAXPROCS"));
    for (String key : List.of("HOME", "USERPROFILE", "TMPDIR", "TEMP", "TMP")) {
      env.put(key, home.toString());
    }
    return builder.redirectOutput(Redirect.DISCARD).redirectError(Redirect.DISCARD);
  }

  private record Command(Process process) implements AutoCloseable {
    int exitCode() throws InterruptedException {
      assertTrue(process.waitFor(20, TimeUnit.SECONDS), "kk-cli command timed out");
      return process.exitValue();
    }

    HostStamp awaitReady(EnvironmentHostQueries hosts) {
      return await()
          .atMost(Duration.ofSeconds(30))
          .until(
              () -> {
                assertTrue(process.isAlive(), "daemon exited before READY");
                return hosts.ready(ID);
              },
              Optional::isPresent)
          .orElseThrow();
    }

    @Override
    public void close() throws InterruptedException {
      if (process.isAlive()) {
        process.destroy();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
          process.descendants().forEach(ProcessHandle::destroyForcibly);
          process.destroyForcibly();
          assertTrue(process.waitFor(10, TimeUnit.SECONDS), "kk-cli process did not stop");
        }
      }
    }
  }
}
