package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Exercises a definite Local START rejection through the production HTTP, worker, PG and Mux path.
 */
@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "KK_LOCALAGENT_PRODUCTION_TEST", matches = "1")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LocalTurnStartRejectionPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String INSTANCE_ID = "22222222-2222-4222-8222-222222222222";

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HarnessStore store;
  @Autowired private HarnessWorkDispatcher workers;
  @Autowired private StudioNoiseKeys noise;
  @Autowired private ObjectMapper json;
  private final HttpClient http = HttpClient.newHttpClient();

  @Test
  void definiteStartRejectionIsDurableAndNeverStartsTwice(@TempDir Path files) throws Exception {
    verifyNoStart(files, "local-turn-reject", "ADMISSION_PAUSED", List.of("START"));
  }

  @Test
  void missingStartReplySealsBeforeSettlingAndNeverStartsTwice(@TempDir Path files)
      throws Exception {
    verifyNoStart(files, "local-turn-drop", "LOCAL_START_SEALED", List.of("START", "SEAL"));
  }

  private void verifyNoStart(Path files, String mode, String error, List<String> expectedControls)
      throws Exception {
    Path rootPath = repositoryRoot();
    Path peerBinary = files.resolve("transport.test");
    Path peerLog = files.resolve("peer.log");
    compileInteropPeer(rootPath, peerBinary, peerLog);

    Long environment = nextId();
    Long actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            Long.class,
            WebAccountTestFixture.ADMIN_USERNAME);
    String token = RegistrationTokens.generate();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config,registration_token_hash) values (?,?,'START rejection fixture','{}'::jsonb,?)",
        environment,
        actor,
        RegistrationTokens.hash(token));
    String agent =
        request(
                "/api/platform/agents",
                """
                {"name":"start-rejection-local","driver":"local","environmentId":"%s","runtime":"claude","tools":[],"skillIds":[],"useProjectSkills":false,"allowDelegation":false,"subagentIds":[],"launchArgs":[]}
                """
                    .formatted(environment),
                201)
            .required("id")
            .asString();
    Path cwd = Files.createDirectory(files.resolve("work"));
    Root placement = place(actor, environment, cwd);

    Path readyFile = files.resolve("peer.ready");
    Path releaseFile = files.resolve("peer.release");
    Path journalDirectory = Files.createDirectory(files.resolve("peer-journal"));
    Path eventsFile = files.resolve("control-events.log");
    ProcessBuilder peerBuilder =
        new ProcessBuilder(peerBinary.toString(), "-test.run=^TestDaemonRegistrationInteropPeer$");
    peerBuilder.redirectErrorStream(true).redirectOutput(peerLog.toFile());
    peerBuilder
        .environment()
        .put("DAEMON_REGISTRATION_DEPLOYMENT_ID", noise.deploymentId().toString());
    peerBuilder
        .environment()
        .putAll(
            Map.of(
                "DAEMON_REGISTRATION_TEST_MODE", mode,
                "DAEMON_REGISTRATION_ENVIRONMENT_ID", environment.toString(),
                "DAEMON_REGISTRATION_STUDIO_URL", origin(),
                "DAEMON_REGISTRATION_INSTANCE_ID", INSTANCE_ID,
                "DAEMON_REGISTRATION_TOKEN", token,
                "DAEMON_REGISTRATION_STUDIO_KEY",
                    Base64.getEncoder().encodeToString(noise.publicKey()),
                "DAEMON_REGISTRATION_READY_FILE", readyFile.toString(),
                "DAEMON_REGISTRATION_RELEASE_FILE", releaseFile.toString(),
                "DAEMON_REGISTRATION_JOURNAL_DIR", journalDirectory.toString(),
                "DAEMON_REGISTRATION_EVENTS_FILE", eventsFile.toString()));

    Process peer = peerBuilder.start();
    try {
      await(
          () -> {
            assertTrue(peer.isAlive(), () -> "Go Mux peer exited: " + PeerCompiler.read(peerLog));
            return Files.exists(readyFile) && isReady(environment) ? Boolean.TRUE : null;
          },
          "registered READY Go Mux peer with local-agent enabled");

      workers.start();
      String thread = "/api/harness/threads/" + placement.thread();
      String turn =
          request(
                  thread + "/turns",
                  """
                  {"agentId":"%s","expectedHeadEntryId":"%s","contents":[{"type":"TEXT","text":"fixture input"}]}
                  """
                      .formatted(agent, placement.head()),
                  200)
              .required("controlId")
              .asString();

      assertEquals(
          "FAILED",
          await(
              () ->
                  "NOT_STARTED".equals(exitState(turn)) && localCleaned(turn)
                      ? jdbc.queryForObject(
                          "select payload ->> 'status' from harness_entry where kind = 'NATIVE_TERMINAL' and payload ->> 'identity' = ? order by sequence desc limit 1",
                          String.class,
                          turn)
                      : null,
              "PostgreSQL terminal no-start outcome"));
      assertEquals(
          "The Local turn was rejected: " + error,
          jdbc.queryForObject(
              """
              select payload #>> '{error,message}' from harness_entry
              where kind = 'NATIVE_TERMINAL' and payload ->> 'identity' = ?
              """,
              String.class,
              turn));
      assertEquals(
          error,
          jdbc.queryForObject(
              """
              select payload #>> '{error,code}' from harness_entry
              where kind = 'NATIVE_TERMINAL' and payload ->> 'identity' = ?
              """,
              String.class,
              turn));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from harness_entry where kind = 'NATIVE_LAUNCH' and payload ->> 'ownerThreadId' = ?",
              Integer.class,
              placement.thread().toString()));
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from harness_entry where kind = 'TURN_START' and payload ->> 'ownerThreadId' = ?",
              Integer.class,
              placement.thread().toString()));
      assertTrue(localCleaned(turn));

      List<String> events = Files.exists(eventsFile) ? Files.readAllLines(eventsFile) : List.of();
      assertEquals(expectedControls, events);
      assertTrue(peer.isAlive(), "the registered daemon peer disconnected after rejection");
    } finally {
      workers.stop();
      Files.writeString(releaseFile, "release");
      if (!peer.waitFor(10, TimeUnit.SECONDS)) {
        peer.destroyForcibly();
        peer.waitFor(5, TimeUnit.SECONDS);
      }
      assertEquals(0, peer.exitValue(), () -> "Go Mux peer failed: " + PeerCompiler.read(peerLog));
    }
  }

  private void compileInteropPeer(Path root, Path binary, Path log) throws Exception {
    ProcessBuilder builder =
        PeerCompiler.builder("go", "test", "-c", "-o", binary.toString(), "./internal/transport")
            .directory(root.resolve("environment").toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    PeerCompiler.awaitCompilation(builder.start(), log, 90);
  }

  static final class PeerCompiler {
    // Linux: keep the session leader unreaped until cancellation so its PGID cannot be reused.
    // The supervisor owns stdin; closing it cancels only the new session's compiler group.
    static ProcessBuilder builder(String... command) {
      var builder =
          new ProcessBuilder(
              "python3",
              "-I",
              "-c",
              """
        import ctypes, os, select, signal, subprocess, sys

        PR_SET_CHILD_SUBREAPER = 36
        if ctypes.CDLL(None).prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
            sys.exit('Cannot supervise compiler descendants')
        signal.signal(signal.SIGCHLD, signal.SIG_DFL)
        compiler = subprocess.Popen(sys.argv[1:], stdin=subprocess.DEVNULL, start_new_session=True)
        try:
            pidfd = os.pidfd_open(compiler.pid)
            ready, _, _ = select.select([sys.stdin, pidfd], [], [])
            if sys.stdin not in ready:
                sys.exit(compiler.wait())
        finally:
            if compiler.returncode is None:
                # setsid completed before Popen returned. Never signal a group supplied by the caller.
                if os.getsid(compiler.pid) != compiler.pid or os.getpgid(compiler.pid) != compiler.pid:
                    sys.exit('Unexpected compiler session')
                os.killpg(compiler.pid, signal.SIGKILL)
                signal.alarm(5)
                compiler.wait()
                while True:
                    try:
                        os.wait()
                    except ChildProcessError:
                        break
        """);
      builder.command().addAll(List.of(command));
      return builder;
    }

    static void awaitCompilation(Process process, Path log, long seconds) throws Exception {
      try (AutoCloseable cleanup = () -> stopCompiler(process)) {
        assertTrue(
            process.waitFor(seconds, TimeUnit.SECONDS), "Go interop peer compilation timed out");
        assertEquals(
            0, process.exitValue(), () -> "Go interop peer compilation failed: " + read(log));
      }
    }

    private static void stopCompiler(Process process) throws Exception {
      if (!process.isAlive()) {
        return;
      }
      process.getOutputStream().close();
      assertTrue(process.waitFor(5, TimeUnit.SECONDS), "compiler group did not exit");
      assertEquals(0, process.exitValue(), "compiler supervisor failed");
    }

    private static String read(Path file) {
      try {
        return Files.readString(file);
      } catch (IOException error) {
        return error.toString();
      }
    }
  }

  private boolean isReady(Long environment) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            select exists(select 1 from environment_connection
                          where environment_id = ? and status = 'READY'
                            and enabled_capabilities @> '["local-agent"]'::jsonb)
            """,
            Boolean.class,
            environment));
  }

  private Long localRunId(String turn) {
    return jdbc.queryForObject(
        """
        select x.execution_id from harness_execution_exit x
        join harness_entry e on e.id = x.turn_start_entry_id
        where x.kind = 'LOCAL_EXECUTION' and e.payload ->> 'identity' = ?
        order by x.created_at desc limit 1
        """,
        Long.class,
        turn);
  }

  private String exitState(String turn) {
    return jdbc
        .query(
            """
            select x.status from harness_execution_exit x
            join harness_entry e on e.id = x.turn_start_entry_id
            where x.kind = 'LOCAL_EXECUTION' and e.payload ->> 'identity' = ?
            order by x.created_at desc limit 1
            """,
            (rs, row) -> rs.getString(1),
            turn)
        .stream()
        .findFirst()
        .orElse("");
  }

  private boolean localCleaned(String turn) {
    Long runId = localRunId(turn);
    Boolean cleaned =
        jdbc.queryForObject(
            """
            select not exists(select 1 from local_execution where id = ?)
              and not exists(select 1 from durable_work where target_kind = 'LOCAL_EXECUTION' and target_id = ?)
            """,
            Boolean.class,
            runId,
            runId);
    return Boolean.TRUE.equals(cleaned);
  }

  private Root place(Long actor, Long environment, Path cwd) {
    Long space = nextId();
    Long session = nextId();
    Long thread = nextId();
    Long head = nextId();
    var settings =
        new BranchSettings(2L, new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    store.transaction(
        tx -> {
          var now = tx.now();
          tx.sessions().insert(new Session(session, "START rejection", now));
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
    Long spaceId = space;
    jdbc.update("insert into chat_space(id,title) values (?, 'START rejection')", spaceId);
    WebTestIds.groups(jdbc, spaceId);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')",
        spaceId,
        actor);
    jdbc.update(
        "insert into chat_space_session(workspace_mode, group_id, space_id,position,session_id,created_by_user_id,environment_id,cwd) values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?,0,?,?,?,?)",
        spaceId,
        spaceId,
        session,
        actor,
        environment,
        cwd.toString());
    return new Root(thread, head);
  }

  private JsonNode request(String route, String body, int status) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(origin() + route))
            .header("Origin", origin())
            .header("Cookie", adminCookieHeader())
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .timeout(Duration.ofSeconds(15))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), () -> route + ": " + response.body());
    return json.readTree(response.body());
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }

  private Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("environment"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root from working directory");
    }
    return current;
  }

  private static <T> T await(Check<T> check, String what) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
    do {
      T value = check.get();
      if (value != null) {
        return value;
      }
      Thread.sleep(25);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("timed out waiting for " + what);
  }

  @FunctionalInterface
  private interface Check<T> {
    T get() throws Exception;
  }

  private record Root(Long thread, Long head) {}
}
