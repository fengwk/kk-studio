package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestIds;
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
import java.util.concurrent.TimeUnit;

/** Shared setup for PostgreSQL, a real Daemon and the Local Agent bridge. */
abstract class LocalProductionChainSupport extends WebPostgresTestSupport {
  @LocalServerPort int port;
  @Autowired JdbcTemplate jdbc;
  @Autowired HarnessStore store;
  @Autowired HarnessWorkDispatcher workers;
  @Autowired private StudioNoiseKeys noise;
  @Autowired ObjectMapper json;
  final HttpClient http = HttpClient.newHttpClient();

  record Root(Long thread, Long head, Long space, Long session) {}

  record LocalFixture(Long environment, Long actor, String token, String agent) {}

  @FunctionalInterface
  interface Check<T> {
    T get() throws Exception;
  }

  @AfterEach
  final void closeHttpClient() {
    http.close();
  }

  LocalFixture registerLocalFixture(String name) throws Exception {
    Long environment = nextId();
    Long actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            Long.class,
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
        {"name":"%s","driver":"local","environmentId":"%s","runtime":"claude","nativeAgent":"fixture-profile","tools":[],"skillIds":[],"useProjectSkills":false,"allowDelegation":false,"subagentIds":[],"launchArgs":[]}
        """
                    .formatted(name, environment),
                null,
                201)
            .required("id")
            .asString();
    return new LocalFixture(environment, actor, token, agent);
  }

  Root place(Long actor, Long environment, Path cwd) {
    Long space = nextId();
    Long session = nextId();
    Long thread = nextId();
    Long head = nextId();
    var settings =
        new BranchSettings(
            2L,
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
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0,
                      1,
                      0,
                      now,
                      now));
          return null;
        });
    jdbc.update("insert into chat_space(id,title) values (?, 'Local fixture')", space);
    WebTestIds.groups(jdbc, space);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        """
        insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id,cwd)
        values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?,0,?,?,?,?)
        """,
        space,
        space,
        session,
        actor,
        environment,
        cwd.toString());
    return new Root(thread, head, space, session);
  }

  ProcessBuilder daemonBuilder(
      Path files,
      Path distribution,
      Long environment,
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
    var card =
        new DaemonBinary.BoundCard(
            daemonOrigin,
            environment.toString(),
            noise.deploymentId(),
            "Local fixture",
            Base64.getEncoder().encodeToString(noise.publicKey()),
            token);
    DaemonBinary.provisionCard(cards, card);
    var builder =
        new ProcessBuilder(
                distribution.resolve("kk-cli").toString(),
                "daemon",
                "start",
                card.selector(),
                "--card-root",
                cards.toString(),
                "--runtime-dir",
                distribution.toString())
            .directory(distribution.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("HOME", home.toString());
    builder.environment().put("OAR_CLAUDE_BIN", distribution.resolve("claude").toString());
    builder
        .environment()
        .put("KK_FIXTURE_CLAUDE_PROBES", files.resolve("fixture-claude-probes").toString());
    builder.environment().put("OAR_OPENCODE_BIN", distribution.resolve("opencode").toString());
    builder
        .environment()
        .put("KK_FIXTURE_OPENCODE_V1", files.resolve("fixture-opencode-v1").toString());
    builder.environment().put("PATH", distribution + ":" + node.getParent() + ":/usr/bin:/bin");
    return builder;
  }

  static Path localAgentTestNode() throws IOException {
    String configured = System.getenv("KK_LOCALAGENT_TEST_NODE");
    if (configured == null || configured.isBlank()) {
      throw new IllegalStateException("KK_LOCALAGENT_TEST_NODE must point to a Node 24 executable");
    }
    return Path.of(configured).toRealPath();
  }

  static void stopDaemon(Process daemon) throws InterruptedException {
    daemon.destroy();
    if (!daemon.waitFor(15, TimeUnit.SECONDS)) {
      daemon.descendants().forEach(ProcessHandle::destroyForcibly);
      assertTrue(daemon.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
    }
  }

  String origin() {
    return "http://127.0.0.1:" + port;
  }

  static <T> T await(Check<T> check, String what) throws Exception {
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

  // A READY lease precedes negotiation. Start only after the required capabilities are applied.
  void awaitReady(Process daemon, Long environment, Path log, String... capabilities)
      throws Exception {
    String required = json.writeValueAsString(capabilities);
    await(
        () -> {
          assertTrue(daemon.isAlive(), () -> "Daemon exited before negotiation; see " + log);
          return Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      """
                      select exists(select 1 from environment_connection
                        where environment_id = ? and status = 'READY' and lease_until > statement_timestamp()
                          and enabled_capabilities @> cast(? as jsonb))
                      """,
                      Boolean.class,
                      environment,
                      required))
              ? Boolean.TRUE
              : null;
        },
        "READY daemon with capabilities " + required);
  }

  JsonNode request(String route, String body, String key, int status) throws Exception {
    return request(route, body, key, status, adminCookieHeader());
  }

  JsonNode request(String route, String body, String key, int status, String cookie)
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
    if (status == 204) {
      assertTrue(response.body().isBlank());
      return json.createObjectNode();
    }
    return json.readTree(response.body());
  }
}
