package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.platform.environment.RegistrationTokens;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** The browser and Daemon use production WebSockets; the Temp row is committed by real S2. */
@EnabledIfEnvironmentVariable(named = "KK_TEMP_INTEROP", matches = "1")
class TempFileRelayPostgresIntegrationTest extends WebPostgresTestSupport {
  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioNoiseKeys noise;
  @Autowired private SystemSettingsSnapshot settings;

  @Test
  void transfersAndReconcilesTempThroughProductionEndpoints(@TempDir Path files) throws Exception {
    Path root = repositoryRoot();
    Path cwd = Files.createDirectory(files.resolve("cwd"));
    Path receiptFile = files.resolve("receipt.id");
    Path daemon = files.resolve("transport.test");
    Path ready = files.resolve("daemon.ready");
    Path release = files.resolve("daemon.release");
    String origin = "http://127.0.0.1:" + port;
    UUID environment = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID otherSpace = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID otherSession = UUID.randomUUID();
    UUID actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            UUID.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    String token = RegistrationTokens.generate();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,daemon_config,registration_token_hash) values (?,?,'temp interop',jsonb_build_object('studioUrl', cast(? as text)),?)",
        environment,
        actor,
        origin,
        RegistrationTokens.hash(token));
    place(space, session, actor, environment, cwd);
    place(otherSpace, otherSession, actor, environment, cwd);

    run(
        new ProcessBuilder("go", "test", "-c", "-o", daemon.toString(), "./internal/transport")
            .directory(root.resolve("daemon").toFile()),
        files.resolve("compile.log"),
        60);
    var builder =
        new ProcessBuilder(
            daemon.toString(), "-test.run=^TestDaemonRegistrationInteropPeer$", "-test.v");
    builder
        .environment()
        .putAll(
            Map.of(
                "DAEMON_REGISTRATION_TEST_MODE", "temp",
                "DAEMON_REGISTRATION_ENVIRONMENT_ID", environment.toString(),
                "DAEMON_REGISTRATION_STUDIO_URL", origin,
                "DAEMON_REGISTRATION_INSTANCE_ID", UUID.randomUUID().toString(),
                "DAEMON_REGISTRATION_TOKEN", token,
                "DAEMON_REGISTRATION_STUDIO_KEY",
                    Base64.getEncoder().encodeToString(noise.publicKey()),
                "DAEMON_REGISTRATION_READY_FILE", ready.toString(),
                "DAEMON_REGISTRATION_RELEASE_FILE", release.toString()));
    Path peerLog = files.resolve("daemon.log");
    try (var managed = new Peer(start(builder, peerLog))) {
      await(
          () -> !managed.process().isAlive() || (Files.exists(ready) && isReady(environment)),
          "wait for daemon READY");
      assertTrue(managed.process().isAlive(), () -> read(peerLog));
      var browser =
          Map.of(
              "KK_TEMP_INTEROP_ORIGIN", origin,
              "KK_TEMP_INTEROP_COOKIE", adminCookieHeader(),
              "KK_TEMP_INTEROP_ENV", environment.toString(),
              "KK_TEMP_INTEROP_SPACE", space.toString(),
              "KK_TEMP_INTEROP_OTHER_SPACE", otherSpace.toString(),
              "KK_TEMP_INTEROP_CWD", cwd.toString(),
              "KK_TEMP_INTEROP_SESSION", session.toString(),
              "KK_TEMP_INTEROP_OTHER_SESSION", otherSession.toString(),
              "KK_TEMP_INTEROP_RECEIPT_FILE", receiptFile.toString());
      runBrowser(root, files, browser, "online", "");
      UUID receipt = UUID.fromString(Files.readString(receiptFile));
      int count =
          jdbc.queryForObject(
              "select count(*) from storage_upload where upload_kind = 'TEMP'", Integer.class);
      assertEquals(1, count, "failed uploads and replays must not add Temp rows");
      assertEquals(
          receipt,
          jdbc.queryForObject(
              "select managed_entry_id from storage_upload where id = ? and owner_user_id = ? and chat_space_id = ? and harness_session_id = ? and environment_id = ? and cwd = ?",
              UUID.class,
              receipt,
              actor,
              space,
              session,
              environment,
              cwd.toString()));
      Path entry =
          cwd.resolve(".kk-studio/temp")
              .resolve(environment.toString())
              .resolve(receipt.toString());
      assertTrue(Files.isRegularFile(entry.resolve("attachment.txt")));
      assertFalse(Files.exists(entry.resolve("attachment.txt.part")));
      if ("1".equals(System.getenv("KK_RTC_INTEROP"))) {
        verifyRtc(root, files, browser);
      }
      Files.delete(entry.resolve("attachment.txt"));
      runBrowser(root, files, browser, "removed", receipt.toString());
      Files.writeString(release, "release");
      assertTrue(managed.process().waitFor(10, TimeUnit.SECONDS));
      assertEquals(0, managed.process().exitValue(), () -> read(peerLog));
      await(() -> !isReady(environment), "wait for daemon to go offline");
      runBrowser(root, files, browser, "offline", receipt.toString());
      jdbc.update(
          "update storage_upload set created_at = statement_timestamp() - interval '2 minutes', expires_at = statement_timestamp() - interval '1 minute' where id = ?",
          receipt);
      runBrowser(root, files, browser, "expired", receipt.toString());
    }
  }

  private void verifyRtc(Path root, Path files, Map<String, String> browser) throws Exception {
    var previous = settings.get();
    settings.replace(
        new SystemSettings(
            previous.tool(),
            previous.aiRuntime(),
            previous.environment(),
            previous.backendNetwork(),
            previous.storageMedia(),
            new SystemSettings.Mux(List.of()),
            previous.advanced()));
    try {
      runBrowser(root, files, browser, "rtc", "");
      assertEquals(
          3,
          jdbc.queryForObject(
              "select count(*) from storage_upload where upload_kind = 'TEMP'", Integer.class),
          "Only the successful direct and fallback transfers may add Temp rows");
    } finally {
      settings.replace(previous);
    }
  }

  private boolean isReady(UUID environment) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY' and lease_until > statement_timestamp())",
            Boolean.class,
            environment));
  }

  private void place(UUID space, UUID session, UUID actor, UUID environment, Path cwd) {
    jdbc.update("insert into chat_space(id,title) values (?, 'Temp relay')", space);
    jdbc.update(
        "insert into chat_space_member(chat_space_id,user_id,role) values (?,?,'OWNER')",
        space,
        actor);
    jdbc.update(
        "insert into harness_session(id,name,created_at) values (?, 'Temp relay', now())", session);
    jdbc.update(
        "insert into chat_space_item(chat_space_id,position,harness_session_id,created_by_user_id,environment_id,cwd) values (?,0,?,?,?,?)",
        space,
        session,
        actor,
        environment,
        cwd.toString());
  }

  private static void runBrowser(
      Path root, Path files, Map<String, String> common, String phase, String receipt)
      throws Exception {
    var browser =
        new ProcessBuilder(
                "npm",
                "--prefix",
                "frontend",
                "test",
                "--",
                "src/platform/mux/relay.studio.interop.test.ts")
            .directory(root.toFile());
    browser.environment().putAll(common);
    browser.environment().put("KK_TEMP_INTEROP_PHASE", phase);
    browser.environment().put("KK_TEMP_INTEROP_RECEIPT", receipt);
    run(browser, files.resolve("browser-" + phase + ".log"), 30);
  }

  private static void await(BooleanSupplier ready, String description) throws InterruptedException {
    long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!ready.getAsBoolean() && System.nanoTime() < expires) {
      Thread.sleep(20);
    }
    assertTrue(ready.getAsBoolean(), description);
  }

  private static void run(ProcessBuilder builder, Path log, int seconds) throws Exception {
    try (var managed = new Peer(start(builder, log))) {
      assertTrue(managed.process().waitFor(seconds, TimeUnit.SECONDS), () -> read(log));
      assertEquals(0, managed.process().exitValue(), () -> read(log));
    }
  }

  private static Process start(ProcessBuilder builder, Path log) throws Exception {
    builder.environment().put("CGO_ENABLED", "0");
    var process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    process.getOutputStream().close();
    return process;
  }

  private static String read(Path path) {
    try {
      return Files.readString(path);
    } catch (Exception e) {
      return "Cannot read process diagnostics: " + e.getClass().getSimpleName();
    }
  }

  private static Path repositoryRoot() {
    for (Path cwd = Path.of("").toAbsolutePath(); cwd != null; cwd = cwd.getParent()) {
      if (Files.isRegularFile(cwd.resolve("daemon/go.mod"))) {
        return cwd;
      }
    }
    throw new IllegalStateException("Repository root not found");
  }

  private record Peer(Process process) implements AutoCloseable {
    @Override
    public void close() throws InterruptedException {
      if (process.isAlive()) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
      }
    }
  }
}
