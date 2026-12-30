package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestIds;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** The browser and Daemon use production WebSockets; the Temp row is committed by real S2. */
@EnabledIfEnvironmentVariable(named = "KK_TEMP_INTEROP", matches = "1")
@Import(WebStorageS3TestConfiguration.class)
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key",
      "spring.datasource.hikari.maximum-pool-size=6"
    })
class TempFileRelayPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final UUID CREATE_KEY = UUID.fromString("88888888-8888-4888-8888-888888888888");

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioNoiseKeys noise;
  @Autowired private ObjectMapper json;
  @Autowired private SystemSettingsSnapshot settings;
  @Autowired private HarnessCommandAcceptanceOrchestrator acceptance;
  @Autowired private HarnessTurnAuthorization authorization;
  @Autowired private AgentRuntimeReader agentRuntimes;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void transfersAndReconcilesTempThroughProductionEndpoints(@TempDir Path files) throws Exception {
    Path root = repositoryRoot();
    Path cwd = Files.createDirectory(files.resolve("cwd"));
    Path receiptFile = files.resolve("receipt.id");
    Path daemon = files.resolve("transport.test");
    Path ready = files.resolve("daemon.ready");
    Path release = files.resolve("daemon.release");
    String origin = "http://127.0.0.1:" + port;
    Long environment = nextId();
    Long space = nextId();
    Long otherSpace = nextId();
    Long session = nextId();
    Long otherSession = nextId();
    Long actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            Long.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    String token = RegistrationTokens.generate();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config,registration_token_hash) values (?,?,'temp interop','{}'::jsonb,?)",
        environment,
        actor,
        RegistrationTokens.hash(token));
    Long threadId = place(space, session, actor, environment, cwd);
    place(otherSpace, otherSession, actor, environment, cwd);

    run(
        new ProcessBuilder("go", "test", "-c", "-o", daemon.toString(), "./internal/transport")
            .directory(root.resolve("environment").toFile()),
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
                "DAEMON_REGISTRATION_DEPLOYMENT_ID", noise.deploymentId().toString(),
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
      String webSocketUrl =
          MuxWebSocketTestClient.withCurrentBuild(
                  URI.create(origin.replace("http:", "ws:") + "/ws/client"))
              .toString();
      var browser =
          new HashMap<>(
              Map.of(
                  "KK_TEMP_INTEROP_ORIGIN", origin,
                  "KK_TEMP_INTEROP_WS_URL", webSocketUrl,
                  "KK_TEMP_INTEROP_COOKIE", adminCookieHeader(),
                  "KK_TEMP_INTEROP_ENV", environment.toString(),
                  "KK_TEMP_INTEROP_SPACE", space.toString(),
                  "KK_TEMP_INTEROP_OTHER_SPACE", otherSpace.toString(),
                  "KK_TEMP_INTEROP_CWD", cwd.toString(),
                  "KK_TEMP_INTEROP_SESSION", session.toString(),
                  "KK_TEMP_INTEROP_OTHER_SESSION", otherSession.toString(),
                  "KK_TEMP_INTEROP_RECEIPT_FILE", receiptFile.toString()));
      browser.put("KK_TEMP_INTEROP_THREAD", threadId.toString());
      runBrowser(root, files, browser, "online", "");
      var receiptIds = Files.readAllLines(receiptFile);
      Long receipt = Long.valueOf(receiptIds.get(0));
      Long draftReceipt = Long.valueOf(receiptIds.get(1));
      int count = jdbc.queryForObject("select count(*) from temp_upload", Integer.class);
      assertEquals(2, count, "only the successful session and draft uploads register receipts");
      assertEquals(
          TempRelayAuthorization.creationKeyHash(actor, space, CREATE_KEY),
          jdbc.queryForObject(
              "select creation_key_hash from temp_upload where id = ? and owner_user_id = ? and space_id = ? and target_session_id is null and consumed_session_id is null and environment_id = ? and cwd = ?",
              String.class,
              draftReceipt,
              actor,
              space,
              environment,
              cwd.toString()));
      assertEquals(
          receipt,
          jdbc.queryForObject(
              "select id from temp_upload where id = ? and owner_user_id = ? and space_id = ? and target_session_id = ? and target_thread_id = ? and environment_id = ? and cwd = ?",
              Long.class,
              receipt,
              actor,
              space,
              session,
              threadId,
              environment,
              cwd.toString()));
      Path entry =
          cwd.resolve(".kk-studio/temp")
              .resolve(noise.deploymentId().toString())
              .resolve(environment.toString())
              .resolve(managedEntry(receipt));
      assertTrue(Files.isRegularFile(entry.resolve("attachment.txt")));
      assertFalse(Files.exists(entry.resolve("attachment.txt.part")));
      if ("1".equals(System.getenv("KK_RTC_INTEROP"))) {
        verifyRtc(root, files, browser);
      }
      Path attachment = entry.getParent().resolve(managedEntry(draftReceipt)).resolve("draft.txt");
      byte[] original = Files.readAllBytes(attachment);
      String cookie = browser.get("KK_TEMP_INTEROP_COOKIE");
      Long createdSession = nextId();
      String archivePath = archivePath(space, createdSession, draftReceipt);
      String wrongArchivePath = archivePath(space, session, draftReceipt);
      String wrongSpacePath = archivePath(otherSpace, createdSession, draftReceipt);
      String downloadPath = archivePath + "/download";
      Long blob;
      try (var http = HttpClient.newHttpClient()) {
        assertArchiveScopeDenied(http, origin, cookie, archivePath(space, session, receipt));
        // A published creation receipt is not yet usable by an existing Session in the same space.
        assertArchiveScopeDenied(http, origin, cookie, wrongArchivePath);
        createSessionWithTemp(actor, space, environment, cwd, createdSession, draftReceipt);
        // With identical space, Environment and cwd, only the consuming Session may save it.
        assertArchiveScopeDenied(http, origin, cookie, wrongArchivePath);
        assertEquals(404, request(http, origin, cookie, "POST", wrongSpacePath).statusCode());
        assertArchiveStatus(request(http, origin, cookie, "GET", archivePath), false);
        assertEquals(404, request(http, origin, cookie, "GET", downloadPath).statusCode());
        // The archive must still verify the bytes against the receipt after real admission.
        byte[] changed = original.clone();
        changed[0] ^= 1;
        Files.write(attachment, changed);
        var mismatch = request(http, origin, cookie, "POST", archivePath);
        assertEquals(
            409, mismatch.statusCode(), () -> new String(mismatch.body(), StandardCharsets.UTF_8));
        assertEquals(
            "TEMP_CONTENT_CHANGED", json.readTree(mismatch.body()).path("reason").asText());
        assertEquals(
            0,
            jdbc.queryForObject(
                "select count(*) from session_blob_ref where session_id = ?",
                Integer.class,
                createdSession));
        Files.write(attachment, original);
        archiveConcurrently(http, origin, cookie, archivePath, draftReceipt);
        blob =
            jdbc.queryForObject(
                "select blob_id from temp_upload_archive where session_id = ? and temp_upload_id = ?",
                Long.class,
                createdSession,
                draftReceipt);
        assertEquals(
            TempRelayAuthorization.creationKeyHash(actor, space, CREATE_KEY),
            jdbc.queryForObject(
                "select creation_key_hash from temp_upload where id = ? and consumed_session_id = ? and consumed_at is not null",
                String.class,
                draftReceipt,
                createdSession));
        assertEquals(
            1,
            jdbc.queryForObject(
                "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
                Integer.class,
                createdSession,
                blob));
        assertEquals(
            1L,
            jdbc.queryForObject(
                "select ref_count from storage_blob where id = ?", Long.class, blob));
        assertEquals(
            0,
            jdbc.queryForObject(
                "select count(*) from storage_upload where cleanup_requested_at is null",
                Integer.class),
            "Both staging uploads must be removed or durably queued for cleanup");
      }
      Files.delete(attachment);
      runBrowser(root, files, browser, "removed", draftReceipt.toString());
      Files.writeString(release, "release");
      assertTrue(managed.process().waitFor(10, TimeUnit.SECONDS));
      assertEquals(0, managed.process().exitValue(), () -> read(peerLog));
      await(() -> !isReady(environment), "wait for daemon to go offline");
      runBrowser(root, files, browser, "offline", draftReceipt.toString());
      // Maintenance deletes expired receipts and skips locked rows. This lock keeps the receipt
      // present, so the grant reports EXPIRED instead of UNAVAILABLE, while still allowing the
      // update.
      try (var holder =
              DriverManager.getConnection(
                  sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
          var lock =
              holder.prepareStatement("select id from temp_upload where id = ? for key share")) {
        holder.setAutoCommit(false);
        lock.setObject(1, draftReceipt);
        lock.executeQuery().close();
        jdbc.update(
            "update temp_upload set created_at = statement_timestamp() - interval '2 minutes', expires_at = statement_timestamp() - interval '1 minute', consumed_at = statement_timestamp() - interval '90 seconds' where id = ?",
            draftReceipt);
        runBrowser(root, files, browser, "expired", draftReceipt.toString());
        holder.rollback();
      }
      jdbc.update("delete from temp_upload where id = ?", draftReceipt);
      try (var http = HttpClient.newHttpClient()) {
        assertArchiveStatus(request(http, origin, cookie, "GET", archivePath), true);
        var download = request(http, origin, cookie, "GET", downloadPath);
        assertEquals(200, download.statusCode());
        assertArrayEquals(original, download.body());
        assertEquals(401, request(http, origin, null, "GET", downloadPath).statusCode());
        assertArchiveStatus(request(http, origin, cookie, "GET", wrongArchivePath), false);
        assertEquals(
            404, request(http, origin, cookie, "GET", wrongArchivePath + "/download").statusCode());
        assertEquals(
            404, request(http, origin, cookie, "GET", wrongSpacePath + "/download").statusCode());
        assertEquals(
            404,
            request(
                    http,
                    origin,
                    cookie,
                    "GET",
                    archivePath(space, createdSession, blob) + "/download")
                .statusCode());
        assertEquals(
            404,
            request(
                    http,
                    origin,
                    cookie,
                    "GET",
                    "/api/chat-spaces/"
                        + space
                        + "/sessions/"
                        + createdSession
                        + "/blobs/"
                        + blob
                        + "/download")
                .statusCode());
        assertArchiveStatus(request(http, origin, cookie, "POST", archivePath), true);
      }
    }
  }

  private String managedEntry(Long receipt) {
    return jdbc.queryForObject(
            "select managed_entry_id from temp_upload where id=?", UUID.class, receipt)
        .toString();
  }

  private void archiveConcurrently(
      HttpClient http, String origin, String cookie, String path, Long receipt) throws Exception {
    var input = httpRequest(origin, cookie, "POST", path);
    var handler = HttpResponse.BodyHandlers.ofByteArray();
    try (var gate =
            DriverManager.getConnection(
                sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
        var lock = gate.prepareStatement("select id from temp_upload where id = ? for update")) {
      gate.setAutoCommit(false);
      lock.setObject(1, receipt);
      lock.executeQuery().close();
      var first = http.sendAsync(input, handler);
      var second = http.sendAsync(input, handler);
      // Both requests must finish staging and queue on the receipt before either can archive.
      await(
          () ->
              Integer.valueOf(2)
                  .equals(
                      jdbc.queryForObject(
                          """
              select count(*) from pg_stat_activity
              where datname = current_database() and wait_event_type = 'Lock'
                and query like '%temp_upload%for update%'
              """,
                          Integer.class)),
          "both archive requests should wait for the Temp receipt lock",
          () -> "first=" + responseDiagnostic(first) + ", second=" + responseDiagnostic(second));
      gate.rollback();
      assertArchiveStatus(first.get(10, TimeUnit.SECONDS), true);
      assertArchiveStatus(second.get(10, TimeUnit.SECONDS), true);
    }
  }

  private void createSessionWithTemp(
      Long actor, Long space, Long environment, Path cwd, Long session, Long receipt) {
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            Long.class,
            actor);
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              var grant =
                  authorization.lockNewSession(actor, space, environment, cwd.toString(), agentId);
              var agent = agentRuntimes.readCurrent(agentId, grant.agentOwnerId(), null);
              var opening =
                  new OpeningTurn(
                      actor,
                      CREATE_KEY,
                      agent.executionOverride(),
                      new AgentMessage(
                          AgentMessageRole.USER, List.of(new TempReceiptMessageContent(receipt))),
                      AgentRuntimeAdapter.ref(agent),
                      grant.placement(),
                      grant.spaceId(),
                      null);
              acceptance
                  .createSession(
                      session,
                      nextId(),
                      "Archive draft",
                      new BranchSettings(agent.agentId(), agent.executionOverride()),
                      opening,
                      id ->
                          jdbc.update(
                              "insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id,cwd) values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?,1,?,?,?,?)",
                              space,
                              space,
                              id,
                              actor,
                              environment,
                              cwd.toString()),
                      null,
                      space)
                  .orElseThrow();
            });
  }

  private static String archivePath(Long space, Long session, Long receipt) {
    return "/api/chat-spaces/"
        + space
        + "/sessions/"
        + session
        + "/temp-attachments/"
        + receipt
        + "/archive";
  }

  private void assertArchiveStatus(HttpResponse<byte[]> response, boolean archived) {
    assertEquals(
        200, response.statusCode(), () -> new String(response.body(), StandardCharsets.UTF_8));
    assertEquals(json.createObjectNode().put("archived", archived), json.readTree(response.body()));
  }

  private void assertArchiveScopeDenied(HttpClient http, String origin, String cookie, String path)
      throws Exception {
    var response = request(http, origin, cookie, "POST", path);
    assertEquals(403, response.statusCode());
    assertEquals("TEMP_ARCHIVE_SCOPE", json.readTree(response.body()).path("reason").asText());
  }

  private static HttpResponse<byte[]> request(
      HttpClient http, String origin, String cookie, String method, String path) throws Exception {
    return http.send(
        httpRequest(origin, cookie, method, path), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static HttpRequest httpRequest(String origin, String cookie, String method, String path) {
    var request =
        HttpRequest.newBuilder(URI.create(origin + path))
            .timeout(Duration.ofSeconds(20))
            .header("Origin", origin)
            .method(method, HttpRequest.BodyPublishers.noBody());
    if (cookie != null) {
      request.header("Cookie", cookie);
    }
    return request.build();
  }

  private void verifyRtc(Path root, Path files, Map<String, String> browser) throws Exception {
    var previous = settings.get();
    SystemSettingsTestFixture.replace(
        settings,
        new SystemSettings(
            previous.tool(),
            previous.aiRuntime(),
            previous.environment(),
            previous.backendNetwork(),
            previous.storageMedia(),
            new SystemSettings.Mux(List.of("stun:127.0.0.1:9"), 0),
            previous.advanced()));
    try {
      runBrowser(root, files, browser, "rtc", "");
      assertEquals(
          5,
          jdbc.queryForObject("select count(*) from temp_upload", Integer.class),
          "Only the warm-up, direct and fallback transfers may add Temp rows");
    } finally {
      SystemSettingsTestFixture.replace(settings, previous);
    }
  }

  private boolean isReady(Long environment) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY' and lease_until > statement_timestamp())",
            Boolean.class,
            environment));
  }

  private Long place(Long space, Long session, Long actor, Long environment, Path cwd) {
    jdbc.update("insert into chat_space(id,title) values (?, 'Temp relay')", space);
    WebTestIds.groups(jdbc, space);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        "insert into harness_session(id,title,created_at) values (?, 'Temp relay', now())",
        session);
    jdbc.update(
        "insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id,cwd) values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?,0,?,?,?,?)",
        space,
        space,
        session,
        actor,
        environment,
        cwd.toString());
    Long entry = nextId();
    Long thread = nextId();
    jdbc.update(
        "insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count) values (?,?,null,'ROOT','{}',0,0)",
        entry,
        session);
    jdbc.update(
        "insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,root_thread_id,kind,execution_control,next_command_sequence,version) values (?,?,null,?,?,?,?,'USER','RUNNABLE',1,0)",
        thread,
        session,
        entry,
        "a".repeat(64),
        "root",
        thread);
    return thread;
  }

  private static void runBrowser(
      Path root, Path files, Map<String, String> common, String phase, String receipt)
      throws Exception {
    var browser =
        new ProcessBuilder(
                "npm",
                "--prefix",
                "client/web",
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
    await(ready, description, () -> "");
  }

  private static void await(BooleanSupplier ready, String description, Supplier<String> diagnostics)
      throws InterruptedException {
    long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!ready.getAsBoolean() && System.nanoTime() < expires) {
      Thread.sleep(20);
    }
    assertTrue(ready.getAsBoolean(), () -> description + "; " + diagnostics.get());
  }

  private static String responseDiagnostic(CompletableFuture<HttpResponse<byte[]>> response) {
    HttpResponse<byte[]> result = response.getNow(null);
    return result == null
        ? "pending"
        : result.statusCode() + " " + new String(result.body(), StandardCharsets.UTF_8);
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
      if (Files.isRegularFile(cwd.resolve("environment/go.mod"))) {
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
