package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "KK_LOCALAGENT_PRODUCTION_TEST", matches = "1")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LocalJobStopProductionChainTest extends WebPostgresTestSupport {
  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HarnessStore store;
  @Autowired private HarnessWorkDispatcher workers;
  @Autowired private StudioNoiseKeys noise;
  @Autowired private ObjectMapper json;
  private final HttpClient http = HttpClient.newHttpClient();

  private record Root(UUID thread, UUID head, UUID space, UUID session) {}

  private record LocalFixture(UUID environment, UUID actor, String token, String agent) {}

  @FunctionalInterface
  interface Check<T> {
    T get() throws Exception;
  }

  @Test
  void stopsNativeClaudeJobAndKeepsTheSessionUsable(@TempDir Path files) throws Exception {
    var fixture = registerLocalFixture("native-job-fixture");
    var root = place(fixture.actor(), fixture.environment(), files);
    Path repo = repositoryRoot();
    Path distribution = Files.createDirectory(files.resolve("distribution"));
    Path bridge = Files.createDirectories(distribution.resolve("runtime/localagent"));
    Path cli = distribution.resolve("claude");
    Files.writeString(
        cli,
        Files.readString(repo.resolve("environment/localagent-bridge/fake-claude.mjs"))
            .replace("800 + index * 200", "10000 + index * 200"));
    Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
    Files.createSymbolicLink(bridge.resolve("node"), localAgentTestNode());
    Files.copy(
        repo.resolve("environment/localagent-bridge/dist/bridge.mjs"),
        bridge.resolve("bridge.mjs"));
    DaemonBinary.build(repo, distribution.resolve("kk-cli"));
    Path log = files.resolve("daemon.log");
    Process daemon =
        launchDaemonInDistribution(
            files, distribution, fixture.environment(), fixture.token(), log, "home", origin());
    try {
      awaitReady(daemon, fixture.environment(), log);
      workers.start();
      String thread = "/api/harness/threads/" + root.thread();
      var receipt =
          request(
              thread + "/turns",
              json.writeValueAsString(
                  Map.of(
                      "agentId",
                      fixture.agent(),
                      "expectedHeadEntryId",
                      root.head().toString(),
                      "contents",
                      List.of(Map.of("type", "TEXT", "text", "BEGIN TWO")))),
              UUID.randomUUID().toString(),
              200);
      String turn = receipt.path("turnId").asString();
      await(
          () -> {
            var view = request(thread, null, null, 200);
            if (view.path("thread").path("status").asString().equals("IDLE")) {
              throw new AssertionError(
                  request("/api/harness/sessions/" + root.session() + "/entries", null, null, 200)
                      .toString());
            }
            return view.path("jobs").size() == 2 ? view : null;
          },
          "two native jobs");
      request(
          thread + "/jobs/job-1/cancel",
          json.writeValueAsString(Map.of("turnId", turn)),
          null,
          204);
      await(
          () -> {
            var page =
                request("/api/harness/sessions/" + root.session() + "/entries", null, null, 200);
            return page.toString().contains("CANCELLED") ? page : null;
          },
          "native cancellation receipt");
      var settled =
          await(
              () -> {
                var view = request(thread, null, null, 200);
                return view.path("thread").path("status").asString().equals("IDLE") ? view : null;
              },
              "native session finishes other job");
      request(
          thread + "/jobs/job-1/cancel",
          json.writeValueAsString(Map.of("turnId", turn)),
          null,
          404);
      var history =
          request("/api/harness/sessions/" + root.session() + "/entries", null, null, 200);
      assertEquals(1, receipts(history, "job-1", "CANCELLED"));
      assertEquals(1, receipts(history, "job-2", "COMPLETED"));
      request(
          thread + "/turns",
          json.writeValueAsString(
              Map.of(
                  "agentId",
                  fixture.agent(),
                  "expectedHeadEntryId",
                  settled.path("thread").path("headEntryId").asString(),
                  "contents",
                  List.of(Map.of("type", "TEXT", "text", "PING")))),
          UUID.randomUUID().toString(),
          200);
      await(
          () -> {
            var page =
                request("/api/harness/sessions/" + root.session() + "/entries", null, null, 200);
            return page.toString().contains("PONG") ? page : null;
          },
          "native session continues after Job stop");
    } finally {
      workers.stop();
      stopDaemon(daemon);
    }
  }

  private static int receipts(JsonNode node, String jobId, String status) {
    int count =
        jobId.equals(node.path("jobId").asString()) && status.equals(node.path("status").asString())
            ? 1
            : 0;
    for (JsonNode child : node) {
      count += receipts(child, jobId, status);
    }
    return count;
  }

  private LocalFixture registerLocalFixture(String name) throws Exception {
    UUID environment = UUID.randomUUID();
    UUID actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            UUID.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    String token = RegistrationTokens.generate();
    jdbc.update(
        """
        insert into environment(id,owner_user_id,name,config,registration_token_hash)
        values (?,?,'Local fixture','{}'::jsonb,?)
        """,
        environment,
        actor,
        RegistrationTokens.hash(token));
    String agent =
        request(
                "/api/platform/agents",
                """
        {"name":"%s","driver":"local","environmentId":"%s","runtime":"claude","nativeAgent":"fixture-profile","tools":[],"skillIds":[],"useProjectSkills":false,"subagentIds":[],"launchArgs":[]}
        """
                    .formatted(name, environment),
                null,
                201)
            .required("id")
            .asString();
    return new LocalFixture(environment, actor, token, agent);
  }

  private Root place(UUID actor, UUID environment, Path cwd) {
    UUID space = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID head = UUID.randomUUID();
    var settings =
        new BranchSettings(
            UUID.fromString("81093e33-bae6-91ab-4afa-a64599475ac4"),
            new ExecutionSelection(
                "local", "{\"runtime\":\"claude\",\"nativeAgent\":\"fixture-profile\"}"));
    store.transaction(
        tx -> {
          var now = tx.now();
          tx.sessions().insert(new Session(session, "Local fixture", now));
          tx.entries().insert(new Entry(head, session, null, new RootPayload(settings), now));
          tx.threads()
              .insert(
                  new ThreadState(
                      thread,
                      session,
                      null,
                      head,
                      Sha256.hex(thread.toString()),
                      "main",
                      thread,
                      null,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0,
                      1,
                      0,
                      now,
                      now));
          return null;
        });
    jdbc.update("insert into chat_space(id,title) values (?, 'Local fixture')", space);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        """
        insert into chat_space_item(space_id,position,session_id,created_by_user_id,environment_id,cwd)
        values (?,0,?,?,?,?)
        """,
        space,
        session,
        actor,
        environment,
        cwd.toString());
    return new Root(thread, head, space, session);
  }

  private Process launchDaemonInDistribution(
      Path files,
      Path distribution,
      UUID environment,
      String token,
      Path log,
      String homeName,
      String daemonOrigin)
      throws Exception {
    Path node = localAgentTestNode();
    Path home = Files.createDirectory(files.resolve(homeName));
    var privateDirectory =
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    Path cards =
        Files.createDirectory(home.resolve(".kk-studio"), privateDirectory).resolve("environments");
    DaemonBinary.provisionCard(
        cards,
        new DaemonBinary.BoundCard(
            daemonOrigin,
            environment.toString(),
            "Local fixture",
            Base64.getEncoder().encodeToString(noise.publicKey()),
            token));
    var builder =
        new ProcessBuilder(
                distribution.resolve("kk-cli").toString(),
                "daemon",
                "start",
                environment.toString(),
                "--card-root",
                cards.toString(),
                "--runtime-dir",
                distribution.toString())
            .directory(distribution.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("HOME", home.toString());
    builder.environment().put("KK_FIXTURE_JOBS", "1");
    builder.environment().put("OAR_CLAUDE_BIN", distribution.resolve("claude").toString());
    builder
        .environment()
        .put("KK_FIXTURE_CLAUDE_PROBES", files.resolve("fixture-claude-probes").toString());
    builder.environment().put("OAR_OPENCODE_BIN", distribution.resolve("opencode").toString());
    builder
        .environment()
        .put("KK_FIXTURE_OPENCODE_V1", files.resolve("fixture-opencode-v1").toString());
    builder.environment().put("PATH", distribution + ":" + node.getParent() + ":/usr/bin:/bin");
    return builder.start();
  }

  private static Path localAgentTestNode() throws IOException {
    String configured = System.getenv("KK_LOCALAGENT_TEST_NODE");
    if (configured == null || configured.isBlank()) {
      throw new IllegalStateException("KK_LOCALAGENT_TEST_NODE must point to a Node 24 executable");
    }
    return Path.of(configured).toRealPath();
  }

  private void awaitReady(Process daemon, UUID environment, Path log) throws Exception {
    await(
        () -> {
          assertTrue(daemon.isAlive(), () -> "Daemon exited before READY; see " + log);
          return Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY')",
                      Boolean.class,
                      environment))
              ? Boolean.TRUE
              : null;
        },
        "READY daemon");
  }

  private static void stopDaemon(Process daemon) throws InterruptedException {
    daemon.destroy();
    if (!daemon.waitFor(15, TimeUnit.SECONDS)) {
      daemon.descendants().forEach(ProcessHandle::destroyForcibly);
      assertTrue(daemon.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
    }
  }

  private JsonNode request(String route, String body, String key, int status) throws Exception {
    return request(route, body, key, status, adminCookieHeader());
  }

  private JsonNode request(String route, String body, String key, int status, String cookie)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(origin() + route))
            .header("Origin", origin())
            .header("Cookie", cookie)
            .timeout(Duration.ofSeconds(10));
    if (body == null) {
      request.GET();
    } else {
      request
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body));
    }
    if (key != null) {
      request.header("Idempotency-Key", key);
    }
    var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), () -> route + " " + response.body());
    return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }

  private static <T> T await(Check<T> check, String what) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
    do {
      T value = check.get();
      if (value != null) {
        return value;
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Timed out waiting for " + what);
  }

  private static Path repositoryRoot() {
    for (Path path = Path.of("").toAbsolutePath(); path != null; path = path.getParent()) {
      if (Files.isRegularFile(path.resolve("environment/go.mod"))) {
        return path;
      }
    }
    throw new IllegalStateException("Repository root not found");
  }
}
