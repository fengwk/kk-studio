package fun.fengwk.kkstudio.web.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;

import javax.net.ssl.SSLContext;
import javax.sql.DataSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** A Start command raced from two independent browser sessions against the same execution root. */
final class CrossNodeTurnReplay implements AutoCloseable {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String MESSAGE = "one cross-node input";
  private final JdbcTemplate jdbc;
  private final Client owner;
  private final Client peer;

  CrossNodeTurnReplay(JdbcTemplate jdbc, URI owner, URI peer, SSLContext tls) {
    this.jdbc = jdbc;
    this.owner = new Client(owner, HttpClient.newHttpClient());
    this.peer = new Client(peer, HttpClient.newBuilder().sslContext(tls).build());
  }

  record Accepted(
      Long sessionId, Long threadId, String path, UUID key, String body, JsonNode receipt) {}

  Accepted submitConcurrently(String environment, Path directory, DataSource barrier)
      throws Exception {
    owner.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    peer.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    assertEquals(owner.actor, peer.actor);
    assertFalse(owner.token.equals(peer.token), "expected independent logins");
    String space = owner.get("/api/chat-spaces").get(0).required("id").asString();
    Long agent =
        jdbc.queryForObject(
            "select id from agent where name='default-assistant' and owner_user_id=?",
            Long.class,
            Long.valueOf(owner.actor));
    String create =
        JSON.createObjectNode()
            .put("title", "Turn replay")
            .put("environmentId", environment)
            .put("workspaceMode", "EXISTING")
            .put("cwd", directory.toString())
            .put("agentId", agent.toString())
            .toString();
    var session =
        owner.post("/api/chat-spaces/" + space + "/sessions", UUID.randomUUID(), create, 200);
    Long sessionId = Long.valueOf(session.required("sessionId").asString());
    Long thread = Long.valueOf(session.required("threadId").asString());
    String root = "/api/harness/threads/" + thread;
    String head = peer.get(root).required("thread").required("headEntryId").asString();
    String body =
        JSON.createObjectNode()
            .put("expectedHeadEntryId", head)
            .put("agentId", agent.toString())
            .set(
                "contents",
                JSON.createArrayNode()
                    .add(JSON.createObjectNode().put("type", "TEXT").put("text", MESSAGE)))
            .toString();
    String path = root + "/turns";
    UUID key = UUID.randomUUID();
    var receipt = race(barrier, thread, path, key, body);
    assertEquals(sessionId.toString(), receipt.required("sessionId").asString());
    assertEquals(thread.toString(), receipt.required("threadId").asString());
    assertEquals(1L, receipt.required("commandSequence").asLong());
    String control = receipt.required("controlId").asString();
    assertTrue(control.matches("[1-9][0-9]*"));
    // Neither dispatcher has started. The queued command itself must point at this Control.
    assertEquals(
        control,
        jdbc.queryForObject(
            """
        select payload ->> 'identity' from harness_thread_command
        where thread_id=? and sequence=1 and submitted_by_user_id=? and kind='USER_MESSAGE'
          and key_kind='EXTERNAL' and idempotency_key=? and applied_entry_id is null
        """,
            String.class,
            thread,
            Long.valueOf(owner.actor),
            key));
    var accepted = new Accepted(sessionId, thread, path, key, body, receipt);
    assertSingleAdmission(accepted);
    return accepted;
  }

  private JsonNode race(DataSource barrier, Long thread, String path, UUID key, String body)
      throws Exception {
    // Observe A's wire response in the test only. The submitting client gets no receipt body.
    var intercepted = new AtomicReference<String>();
    HttpResponse.BodyHandler<Void> loseReceipt =
        info ->
            BodySubscribers.mapping(
                BodySubscribers.ofString(StandardCharsets.UTF_8),
                wire -> {
                  intercepted.set(wire);
                  return null;
                });
    CompletableFuture<HttpResponse<Void>> lost;
    CompletableFuture<HttpResponse<String>> other;
    // Hold the same tree lock as ThreadOperationAdmission until BOTH requests have completed
    // preflight and real host preparation. A client-side barrier alone could serialize them.
    try (var gate = barrier.getConnection()) {
      gate.setAutoCommit(false);
      try (var lock =
          gate.prepareStatement(
              "select pg_advisory_xact_lock(hashtextextended('harness-tree:' || cast(? as text), 0))")) {
        lock.setLong(1, thread);
        lock.execute();
        lost = owner.http.sendAsync(owner.request(path, key, body), loseReceipt);
        awaitAdmissions(gate, 1, lost);
        other = peer.http.sendAsync(peer.request(path, key, body), BodyHandlers.ofString());
        awaitAdmissions(gate, 2, other);
      } finally {
        gate.rollback();
      }
    }
    // A loses its receipt. B must recover the same accepted command even before execution.
    assertEquals(200, lost.get(30, TimeUnit.SECONDS).statusCode());
    var reply = other.get(30, TimeUnit.SECONDS);
    assertEquals(200, reply.statusCode(), reply.body());
    var receipt = JSON.readTree(reply.body());
    assertEquals(JSON.readTree(intercepted.get()), receipt);
    return receipt;
  }

  private static void awaitAdmissions(
      Connection gate, int expected, CompletableFuture<? extends HttpResponse<?>> pending)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    try (var query =
        gate.prepareStatement(
            """
        select count(distinct waiter.pid) from pg_locks holder join pg_locks waiter
          using (locktype, database, classid, objid, objsubid)
        where holder.pid=pg_backend_pid() and holder.locktype='advisory'
          and holder.granted and not waiter.granted
        """)) {
      do {
        if (pending.isDone()) {
          var response = pending.get();
          throw new AssertionError(
              "Turn returned before admission: HTTP "
                  + response.statusCode()
                  + " "
                  + response.body());
        }
        try (var result = query.executeQuery()) {
          result.next();
          if (result.getInt(1) == expected) {
            return;
          }
        }
        TimeUnit.MILLISECONDS.sleep(20);
      } while (System.nanoTime() < deadline);
    }
    throw new AssertionError("Expected " + expected + " pending turn admissions on the same tree");
  }

  void verifyReplayAfterExecution(Accepted turn) throws Exception {
    // The original head is now stale. Replay must use the applied command, not today's head.
    for (var client : List.of(peer, owner)) {
      assertEquals(turn.receipt(), client.post(turn.path(), turn.key(), turn.body(), 200));
    }
    assertKeyConflict(
        peer.post(turn.path(), turn.key(), turn.body().replace(MESSAGE, "changed input"), 409));
    verifyOtherMember(turn);
    assertSingleAdmission(turn);
    assertEquals(
        turn.receipt().required("controlId").asString(),
        jdbc.queryForObject(
            """
        select e.payload ->> 'identity' from harness_thread_command c
        join harness_entry e on e.id=c.applied_entry_id
        where c.thread_id=? and c.payload is null and e.kind='TURN_START'
        """,
            String.class,
            turn.threadId()));
    assertEquals(
        List.of(
            "TURN_START", "USER:" + MESSAGE, "ASSISTANT:cross-node builtin response", "COMPLETED"),
        jdbc.queryForList(
            """
            select case kind when 'MESSAGE' then (payload #>> '{message,role}') || ':' ||
                (payload #>> '{message,contents,0,text}')
              when 'TURN_END' then payload ->> 'outcome' else kind end
            from harness_entry where session_id=? and kind not in ('ROOT','SYSTEM') order by sequence
            """,
            String.class,
            turn.sessionId()));
  }

  private void assertSingleAdmission(Accepted turn) {
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread_command where thread_id=?",
            Integer.class,
            turn.threadId()));
    assertEquals(
        List.of(Long.valueOf(turn.receipt().required("controlId").asString())),
        jdbc.queryForList(
            "select control_id from harness_control_authorization where thread_id=?",
            Long.class,
            turn.threadId()));
  }

  private void verifyOtherMember(Accepted turn) throws Exception {
    var grant =
        jdbc.queryForMap(
            """
        select space_id, agent_id, environment_id from harness_control_authorization
        where thread_id=? and actor_id=?
        """,
            turn.threadId(),
            Long.valueOf(owner.actor));
    String space = "/api/chat-spaces/" + grant.get("space_id");
    String username = "turn-peer";
    String password = UUID.randomUUID().toString();
    var member =
        owner.post(
            "/api/users",
            UUID.randomUUID(),
            JSON.writeValueAsString(
                Map.of("username", username, "password", password, "role", "USER")),
            200);
    owner.put(space + "/members/" + member.required("id").asString(), "{\"role\":\"MEMBER\"}");
    owner.put(space + "/agents/" + grant.get("agent_id"), "");
    owner.put(space + "/environments/" + grant.get("environment_id"), "");
    try (var memberClient = new Client(owner.origin, HttpClient.newHttpClient())) {
      memberClient.login(username, password);
      memberClient.get("/api/harness/threads/" + turn.threadId());
      assertKeyConflict(memberClient.post(turn.path(), turn.key(), turn.body(), 409));
    }
  }

  private static void assertKeyConflict(JsonNode problem) {
    assertEquals("IDEMPOTENCY_KEY_REUSED", problem.required("reason").asString());
    assertFalse(problem.has("controlId"));
    assertFalse(problem.has("commandSequence"));
  }

  @Override
  public void close() {
    owner.close();
    peer.close();
  }

  private static final class Client implements AutoCloseable {
    private final URI origin;
    private final HttpClient http;
    private final String cookieName;
    private String actor;
    private String token;

    private Client(URI origin, HttpClient http) {
      this.origin = origin;
      this.http = http;
      cookieName =
          "https".equals(origin.getScheme())
              ? StudioBrowserSession.SECURE_COOKIE
              : StudioBrowserSession.COOKIE;
    }

    private void login(String username, String password) throws Exception {
      var request =
          HttpRequest.newBuilder(origin.resolve("/api/auth/login"))
              .timeout(Duration.ofSeconds(10))
              .header("Origin", origin.toString())
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      JSON.writeValueAsString(Map.of("username", username, "password", password))))
              .build();
      var response = http.send(request, BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      actor = JSON.readTree(response.body()).required("id").asString();
      token =
          response.headers().allValues("set-cookie").stream()
              .filter(value -> value.startsWith(cookieName + "="))
              .findFirst()
              .orElseThrow()
              .substring(cookieName.length() + 1)
              .split(";", 2)[0];
    }

    private HttpRequest.Builder authenticated(String path) {
      return HttpRequest.newBuilder(origin.resolve(path))
          .timeout(Duration.ofSeconds(30))
          .header("Origin", origin.toString())
          .header("X-Studio-Account", actor)
          .header("Cookie", cookieName + "=" + token)
          .header("Content-Type", "application/json");
    }

    private HttpRequest request(String path, UUID key, String body) {
      return authenticated(path)
          .header("Idempotency-Key", key.toString())
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build();
    }

    private JsonNode get(String path) throws Exception {
      var response = http.send(authenticated(path).GET().build(), BodyHandlers.ofString());
      assertEquals(200, response.statusCode(), response.body());
      return JSON.readTree(response.body());
    }

    private JsonNode post(String path, UUID key, String body, int expected) throws Exception {
      var response = http.send(request(path, key, body), BodyHandlers.ofString());
      assertEquals(expected, response.statusCode(), response.body());
      return JSON.readTree(response.body());
    }

    private void put(String path, String body) throws Exception {
      var response =
          http.send(
              authenticated(path).PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
              BodyHandlers.ofString());
      assertEquals(200, response.statusCode(), response.body());
    }

    @Override
    public void close() {
      http.close();
    }
  }
}
