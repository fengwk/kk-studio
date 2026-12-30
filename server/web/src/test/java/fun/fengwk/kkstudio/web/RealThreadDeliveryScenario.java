package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.studio.ChatSpaceService;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Asserts durable public-Thread effects of commands issued by an actual execution shell. */
final class RealThreadDeliveryScenario {
  private final EnvironmentExecProcessIntegrationTest fixture;
  private final StudioAccountService accounts;
  private final ChatSpaceService spaces;
  private final JdbcTemplate jdbc;
  private final HarnessStore store;
  private final ThreadProcessor processor;
  private final JsonMapper json;
  private final HttpClient http = HttpClient.newHttpClient();

  RealThreadDeliveryScenario(
      EnvironmentExecProcessIntegrationTest fixture,
      StudioAccountService accounts,
      ChatSpaceService spaces,
      JdbcTemplate jdbc,
      HarnessStore store,
      ThreadProcessor processor,
      JsonMapper json) {
    this.fixture = fixture;
    this.accounts = accounts;
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.store = store;
    this.processor = processor;
    this.json = json;
  }

  void run(Path temp) throws Exception {
    String username = "thread-delivery-user";
    String password = "thread-delivery-test-only";
    var actor = accounts.create(username, password, StudioRole.USER).id();
    var login = accounts.login(username, password);
    var space = spaces.create(actor, "Thread delivery").id();
    var otherSpace = spaces.create(actor, "Other thread space").id();
    var catalog = seedCatalog(actor);
    try (var cli =
        fixture.openRealCli(
            temp, login, space, catalog.agent(), "thread-delivery", "workspace", null)) {
      var send = seedTarget(cli, actor, space, catalog, 0, false);
      var branch = seedTarget(cli, actor, space, catalog, 1, false);
      var stop = seedTarget(cli, actor, space, catalog, 0, true);
      var yolo = seedTarget(cli, actor, space, catalog, 0, false);
      var compact = seedTarget(cli, actor, space, catalog, 2, false);
      var outside = seedTarget(cli, actor, otherSpace, catalog, 2, false);
      fixture.revokeFixtureSpace(actor, otherSpace);
      assertAll(
          () -> sendAndWait(cli, login, catalog, send, outside),
          () -> branch(cli, login, branch, outside),
          () -> stop(cli, login, stop),
          () -> yolo(cli, login, yolo),
          () -> compact(cli, login, compact, outside));
    }
  }

  private void sendAndWait(
      RealExecutionCli cli,
      StudioAccountService.Login login,
      Catalog catalog,
      Target target,
      Target outside)
      throws Exception {
    String key = UUID.randomUUID().toString();
    String message = "Deliver a literal message\nwith a second line.";
    rejected(
        cli,
        "FORBIDDEN",
        "message",
        "send",
        outside.thread(),
        "--head",
        outside.head().toString(),
        "--agent",
        catalog.agent().toString(),
        "--message",
        message,
        "--key",
        key);
    assertEquals(0L, dispatches(cli, key));
    assertTrue(StoreTestSupport.loadCommandsByThread(store, outside.thread()).isEmpty());

    String[] args = {
      "thread",
      "message",
      "send",
      target.thread().toString(),
      "--head",
      target.head().toString(),
      "--agent",
      catalog.agent().toString(),
      "--message",
      message,
      "--key",
      key
    };
    var delivery = cli.ok(args);
    var command =
        assertDelivery(cli, login, target.session(), target.thread(), key, message, delivery);
    assertEquals(delivery, cli.ok(args));
    assertEquals(1, StoreTestSupport.loadCommandsByThread(store, target.thread()).size());
    assertEquals(1L, dispatches(cli, key));

    rejected(
        cli, "FORBIDDEN", "execution", "wait", outside.thread(), "--key", key, "--timeout", "0");
    var queued =
        cli.ok(
            "thread",
            "execution",
            "wait",
            target.thread().toString(),
            "--key",
            key,
            "--timeout",
            "0");
    assertEquals("QUEUED", queued.path("status").asText());
    assertTrue(queued.required("timedOut").asBoolean());
    assertFalse(queued.has("appliedEntryId"), queued.toString());
    assertEquals(command, command(target.thread(), key));

    // Only run the real Thread worker, not the separate model worker.
    UUID node =
        jdbc.queryForObject(
            "select cluster_node_id from environment_connection where environment_id = ?",
            UUID.class,
            cli.environment().value());
    var claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(1), node))
            .orElseThrow();
    assertEquals(target.thread(), claim.target().id());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim));
    var applied = command(target.thread(), key);
    var waited =
        cli.ok(
            "thread",
            "execution",
            "wait",
            target.thread().toString(),
            "--key",
            key,
            "--timeout",
            "0");
    assertEquals("APPLIED", waited.path("status").asText());
    assertFalse(waited.required("timedOut").asBoolean());
    assertEquals(delivery.required("controlId"), waited.required("controlId"));
    assertEquals(applied.appliedEntryId().toString(), waited.path("appliedEntryId").asText());
    var turnStart =
        assertInstanceOf(TurnStartPayload.class, entry(applied.appliedEntryId()).payload());
    assertEquals(target.thread(), turnStart.ownerThreadId());
    assertEquals(id(delivery, "controlId"), turnStart.identity().controlId());
    var head = entry(id(webThread(cli, login, target.thread()), "headEntryId"));
    assertEquals(applied.appliedEntryId(), head.parentEntryId());
    assertEquals(
        text(AgentMessageRole.USER, message),
        assertInstanceOf(MessagePayload.class, head.payload()).message());
  }

  private void branch(
      RealExecutionCli cli, StudioAccountService.Login login, Target source, Target outside)
      throws Exception {
    String key = UUID.randomUUID().toString();
    String title = "Delivery branch";
    String message = "Start from the selected completed turn.";
    rejected(
        cli,
        "FORBIDDEN",
        "branch",
        "create",
        outside.thread(),
        "--at",
        outside.head().toString(),
        "--name",
        title,
        "--message",
        message,
        "--key",
        key);
    assertEquals(0L, dispatches(cli, key));
    assertEquals(
        1L, count("select count(*) from harness_thread where session_id = ?", outside.session()));

    var delivery =
        cli.ok(
            "thread",
            "branch",
            "create",
            source.thread().toString(),
            "--at",
            source.head().toString(),
            "--name",
            title,
            "--message",
            message,
            "--key",
            key);
    Long branch = id(delivery, "threadId");
    assertNotEquals(source.thread(), branch);
    assertDelivery(cli, login, source.session(), branch, key, message, delivery);
    var state = state(branch);
    assertEquals(ThreadKind.USER, state.kind());
    assertNull(state.parentThreadId());
    assertEquals(branch, state.rootThreadId());
    assertEquals(source.head(), state.headEntryId());
    assertEquals(source.head(), state(source.thread()).headEntryId());
    assertEquals(title, webThread(cli, login, branch).path("name").asText());
  }

  private void stop(RealExecutionCli cli, StudioAccountService.Login login, Target target)
      throws Exception {
    String key = UUID.randomUUID().toString();
    rejected(
        cli,
        "TURN_TARGET_INACTIVE",
        "execution",
        "stop",
        target.thread(),
        "--control",
        cli.controlId().toString(),
        "--key",
        key);
    assertEquals(target.head(), state(target.thread()).headEntryId());
    assertEquals(
        0L,
        count(
            "select count(*) from harness_thread_stop_receipt where thread_id = ?",
            target.thread()));

    var receipt =
        cli.ok(
            "thread",
            "execution",
            "stop",
            target.thread().toString(),
            "--control",
            target.control().toString(),
            "--key",
            key);
    assertEquals("STOPPED", receipt.path("status").asText());
    var stopped = webThread(cli, login, target.thread());
    assertEquals("STOPPED", stopped.path("executionControl").asText());
    Long boundary =
        jdbc.queryForObject(
            """
        select stop_boundary_entry_id from harness_thread_stop_receipt
        where thread_id = ? and stop_request_id = ? and actor_id = ? and control_id = ?
        """,
            Long.class,
            target.thread(),
            UUID.fromString(key),
            login.user().id(),
            target.control());
    assertEquals(boundary, id(stopped, "headEntryId"));
    assertEquals(
        TurnEndOutcome.STOPPED,
        assertInstanceOf(TurnEndPayload.class, entry(boundary).payload()).outcome());
    assertFalse(state(cli.threadId()).executionControl().isStopped());
  }

  private void yolo(RealExecutionCli cli, StudioAccountService.Login login, Target target)
      throws Exception {
    long version = state(target.thread()).version();
    assertTrue(
        cli.run(
                "thread",
                "yolo",
                target.thread().toString(),
                "--enabled",
                "true",
                "--expect-version",
                Long.toString(version))
            .error());
    assertNull(state(target.thread()).yoloEnabledBy());
    assertEquals(version, state(target.thread()).version());

    // Enable as the synthetic user through the explicit Web action, never from an execution.
    var request =
        webRequest(cli, login, target.thread(), "/yolo")
            .header("Origin", cli.studio().toString())
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("{\"yoloEnabled\":true}"))
            .build();
    var enabled = sendWeb(request);
    assertTrue(enabled.required("yoloEnabled").asBoolean());
    assertEquals(login.user().id(), state(target.thread()).yoloEnabledBy());
    long enabledVersion = state(target.thread()).version();
    assertTrue(
        cli.run(
                "thread",
                "yolo",
                target.thread().toString(),
                "--enabled",
                "false",
                "--expect-version",
                Long.toString(enabledVersion))
            .error());
    assertEquals(enabledVersion, state(target.thread()).version());
    assertEquals(login.user().id(), state(target.thread()).yoloEnabledBy());
    var disabled =
        sendWeb(
            webRequest(cli, login, target.thread(), "/yolo")
                .header("Origin", cli.studio().toString())
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"yoloEnabled\":false}"))
                .build());
    assertFalse(disabled.required("yoloEnabled").asBoolean());
    assertNull(state(target.thread()).yoloEnabledBy());
    var current = webThread(cli, login, target.thread());
    assertFalse(current.required("yoloEnabled").asBoolean());
    assertEquals(enabledVersion + 1, current.required("version").asLong());
  }

  private void compact(
      RealExecutionCli cli, StudioAccountService.Login login, Target target, Target outside)
      throws Exception {
    rejected(
        cli,
        "FORBIDDEN",
        "history",
        "compact",
        outside.thread(),
        "--head",
        outside.head().toString());
    rejected(
        cli,
        "HEAD_CHANGED",
        "history",
        "compact",
        target.thread(),
        "--head",
        target.root().toString());
    assertEquals(target.head(), state(target.thread()).headEntryId());
    assertEquals(outside.head(), state(outside.thread()).headEntryId());

    var accepted =
        cli.ok(
            "thread",
            "history",
            "compact",
            target.thread().toString(),
            "--head",
            target.head().toString());
    assertEquals("ACCEPTED", accepted.path("status").asText());
    Long startId = id(accepted, "compactionStartEntryId");
    var start = entry(startId);
    assertEquals(target.head(), start.parentEntryId());
    var payload = assertInstanceOf(CompactionStartPayload.class, start.payload());
    assertEquals(login.user().id(), payload.identity().actorId());
    assertEquals(id(accepted, "controlId"), payload.identity().controlId());
    var child = state(payload.compaction().childThreadId());
    assertEquals(ThreadKind.COMPACTION, child.kind());
    assertEquals(target.thread(), child.rootThreadId());
    assertEquals(startId, id(webThread(cli, login, target.thread()), "headEntryId"));
  }

  private ThreadCommand assertDelivery(
      RealExecutionCli cli,
      StudioAccountService.Login login,
      Long session,
      Long thread,
      String key,
      String message,
      JsonNode receipt) {
    assertEquals(session, id(receipt, "sessionId"));
    assertEquals(thread, id(receipt, "threadId"));
    assertEquals(key, receipt.path("key").asText());
    var command = command(thread, key);
    assertEquals(command.sequence(), receipt.required("commandSequence").asLong());
    assertEquals(login.user().id(), command.submittedBy());
    var payload = assertInstanceOf(UserMessageCommandPayload.class, command.payload());
    assertEquals(text(AgentMessageRole.USER, message), payload.message());
    assertEquals(payload.identity().controlId(), id(receipt, "controlId"));
    assertEquals(
        1L,
        count(
            """
        select count(*) from space_command_dispatch
        where source_control_id = ? and source_thread_id = ? and actor_user_id = ?
          and command_key = ? and target_thread_id = ? and target_sequence = ?
          and target_control_id = ? and starts_control
        """,
            cli.controlId(),
            cli.threadId(),
            login.user().id(),
            UUID.fromString(key),
            thread,
            command.sequence(),
            payload.identity().controlId()));
    return command;
  }

  private Target seedTarget(
      RealExecutionCli cli,
      Long actor,
      Long space,
      Catalog catalog,
      int closedTurns,
      boolean openTurn) {
    var target =
        store.transaction(
            tx -> {
              Long session = tx.nextId();
              Long thread = tx.nextId();
              Long root = tx.nextId();
              Long head = root;
              Long control = null;
              var settings = new BranchSettings(catalog.agent(), null);
              var now = tx.now();
              tx.sessions().insert(StoreTestSupport.session(session));
              tx.entries().insert(new Entry(root, session, null, new RootPayload(settings), now));
              var threadState = StoreTestSupport.threadState(thread, session, root, 1, 0, now, now);
              tx.threads().insert(threadState);
              for (int i = 0; i < closedTurns + (openTurn ? 1 : 0); i++) {
                control = tx.nextId();
                var identity =
                    new TurnIdentity(
                        control,
                        actor,
                        space,
                        new TurnIdentity.AgentRef(catalog.agent(), actor, "builtin"),
                        new TurnIdentity.Placement(
                            cli.environment().value(), actor, cli.workdir().toString()),
                        List.of());
                Long start = tx.nextId();
                tx.entries()
                    .insert(
                        new Entry(
                            start,
                            session,
                            head,
                            new TurnStartPayload(TurnStartReason.INPUT, settings, thread, identity),
                            now));
                head = tx.nextId();
                tx.entries()
                    .insert(
                        new Entry(
                            head,
                            session,
                            start,
                            new MessagePayload(
                                text(AgentMessageRole.USER, "history word ".repeat(8_000)),
                                null,
                                null),
                            now));
                if (i < closedTurns) {
                  Long assistant = tx.nextId();
                  var metadata =
                      new AssistantMessageMetadata(
                          GenerationStopReason.COMPLETE,
                          new ModelUsage(8000L, 2L, 0L, 0L, Map.of(), 0L, 8002L),
                          null,
                          ModelSelection.model(catalog.model(), "default"),
                          now,
                          null);
                  tx.entries()
                      .insert(
                          new Entry(
                              assistant,
                              session,
                              head,
                              new MessagePayload(
                                  text(AgentMessageRole.ASSISTANT, "Completed fixture reply."),
                                  metadata,
                                  null),
                              now));
                  head = tx.nextId();
                  tx.entries()
                      .insert(
                          new Entry(
                              head,
                              session,
                              assistant,
                              new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                              now));
                }
              }
              if (!root.equals(head)) {
                tx.threads().update(threadState.advanceHead(head, now));
              }
              return new Target(session, thread, root, head, control);
            });
    jdbc.update(
        """
        insert into space_session
          (workspace_mode, folder_id, space_id, session_id, position, environment_id, cwd, created_by_user_id)
        values ('EXISTING', null,
          ?, ?, (select coalesce(max(position) + 1, 0) from space_session where space_id = ?), ?, ?, ?)
        """,
        space,
        target.session(),
        space,
        cli.environment().value(),
        cli.workdir().toString(),
        actor);
    return target;
  }

  private Catalog seedCatalog(Long actor) {
    var catalog = store.transaction(tx -> new Catalog(tx.nextId(), tx.nextId(), tx.nextId()));
    jdbc.update(
        """
        insert into provider (id, owner_user_id, name, kind, base_url, credential)
        values (?, ?, 'delivery-offline', 'openai', 'http://127.0.0.1:1/v1', 'fixture-only')
        """,
        catalog.provider(),
        actor);
    jdbc.update(
        """
        insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)
        select ?, ?, name, kind, ?, upstream_model_id, config from model where name = 'acceptance-stub'
        """,
        catalog.model(),
        actor,
        catalog.provider());
    jdbc.update(
        """
        insert into agent (id, owner_user_id, name, driver, default_model_id, system_prompt, variant,
          tools, cli_permissions)
        values (?, ?, 'delivery-agent', 'builtin', ?, 'Fixture prompt.', 'default', '{}', '{READ,COLLABORATE}')
        """,
        catalog.agent(),
        actor,
        catalog.model());
    return catalog;
  }

  private void rejected(
      RealExecutionCli cli,
      String code,
      String category,
      String operation,
      Long thread,
      String... options)
      throws Exception {
    String[] args = new String[options.length + 4];
    args[0] = "thread";
    args[1] = category;
    args[2] = operation;
    args[3] = thread.toString();
    System.arraycopy(options, 0, args, 4, options.length);
    var result = cli.run(args);
    assertTrue(result.error(), operation + " should reject with " + code);
    result.assertCapabilityFailure();
    var diagnostic =
        result
            .text()
            .lines()
            .filter(line -> line.startsWith("{"))
            .findFirst()
            .map(json::readTree)
            .orElseThrow(() -> new AssertionError(result.text()));
    assertEquals(code, diagnostic.path("code").asText(), result.text());
    assertEquals("NOT_STARTED", diagnostic.path("outcome").asText(), result.text());
  }

  private JsonNode webThread(RealExecutionCli cli, StudioAccountService.Login login, Long thread)
      throws Exception {
    return sendWeb(webRequest(cli, login, thread, "").GET().build()).required("thread");
  }

  private static HttpRequest.Builder webRequest(
      RealExecutionCli cli, StudioAccountService.Login login, Long thread, String suffix) {
    return HttpRequest.newBuilder(cli.studio().resolve("/api/harness/threads/" + thread + suffix))
        .timeout(Duration.ofSeconds(10))
        .header("Cookie", StudioBrowserSession.COOKIE + "=" + login.token());
  }

  private JsonNode sendWeb(HttpRequest request) throws Exception {
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return json.readTree(response.body());
  }

  private long dispatches(RealExecutionCli cli, String key) {
    return count(
        "select count(*) from space_command_dispatch where source_control_id = ? and command_key = ?",
        cli.controlId(),
        UUID.fromString(key));
  }

  private long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  private ThreadCommand command(Long thread, String key) {
    return store.readSnapshot(
        tx ->
            tx.commands()
                .findByIdempotencyKey(thread, CommandKeyKind.EXTERNAL, UUID.fromString(key))
                .orElseThrow());
  }

  private ThreadState state(Long thread) {
    return store.readSnapshot(tx -> tx.threads().find(thread).orElseThrow());
  }

  private Entry entry(Long entry) {
    return store.readSnapshot(tx -> tx.entries().find(entry).orElseThrow());
  }

  private static Long id(JsonNode node, String field) {
    return Long.valueOf(node.required(field).asText());
  }

  private static AgentMessage text(AgentMessageRole role, String value) {
    return new AgentMessage(role, List.of(new TextMessageContent(value)));
  }

  private record Target(Long session, Long thread, Long root, Long head, Long control) {}

  private record Catalog(Long provider, Long model, Long agent) {}
}
