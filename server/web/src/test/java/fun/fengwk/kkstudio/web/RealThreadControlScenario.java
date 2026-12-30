package fun.fengwk.kkstudio.web;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Exercises Thread controls from a real shell execution, without dispatching a model. */
final class RealThreadControlScenario {
  private static final Long AGENT_OWNER = 1L;
  private static final String ANSWERS = "{\"answers\":[[\"stable\"]]}";

  private final HarnessStore store;
  private final HarnessRuntime runtime;
  private final JdbcTemplate jdbc;
  private final StudioAccountService accounts;
  private final ChatSpaceService spaces;
  private final ShellJobProcessor shellJobs;
  private final UUID nodeId;

  RealThreadControlScenario(
      HarnessStore store,
      HarnessRuntime runtime,
      JdbcTemplate jdbc,
      StudioAccountService accounts,
      ChatSpaceService spaces,
      ShellJobProcessor shellJobs,
      UUID nodeId) {
    this.store = store;
    this.runtime = runtime;
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.spaces = spaces;
    this.shellJobs = shellJobs;
    this.nodeId = nodeId;
  }

  @FunctionalInterface
  interface OpenCli {
    RealExecutionCli open(
        Path temp,
        StudioAccountService.Login user,
        Long space,
        Long agent,
        String environment,
        String workspace,
        String privateMarker)
        throws Exception;
  }

  void verify(Path temp, OpenCli open) throws Exception {
    String password = "thread-controls-fixture";
    accounts.create("thread-controls-actor", password, StudioRole.USER);
    var actor = accounts.login("thread-controls-actor", password);
    Long actorId = actor.user().id();
    Long space = spaces.create(actorId, "thread controls").id();
    Long otherSpace = spaces.create(actorId, "other thread controls").id();
    Long sourceAgent =
        jdbc.queryForObject(
            "select id from agent where owner_user_id=? and name='default-assistant'",
            Long.class,
            AGENT_OWNER);
    Long targetAgent = nextId();
    assertEquals(
        1,
        jdbc.update(
            """
        insert into agent (id, owner_user_id, name, driver, default_model_id, variant)
        select ?, owner_user_id, 'thread-control-reviewer', driver, default_model_id, variant
        from agent where id = ?
        """,
            targetAgent,
            sourceAgent));
    for (Long id : List.of(space, otherSpace)) {
      jdbc.update(
          "insert into chat_space_member (space_id, user_id, role) values (?, ?, 'MEMBER')",
          id,
          AGENT_OWNER);
      for (Long agent : List.of(sourceAgent, targetAgent)) {
        jdbc.update(
            "insert into chat_space_agent (space_id, agent_id, shared_by_user_id) values (?, ?, ?)",
            id,
            agent,
            AGENT_OWNER);
      }
    }
    try (var cli =
        open.open(temp, actor, space, sourceAgent, "thread-controls", "workspace", null)) {
      jdbc.update(
          "insert into chat_space_environment (space_id, environment_id, shared_by_user_id) values (?, ?, ?)",
          space,
          cli.environment().value(),
          actorId);
      var fixture = new Fixture(cli, actorId, space, otherSpace, sourceAgent, targetAgent);
      assertAll(
          "real kk-cli Thread controls",
          () -> verifyJobs(fixture),
          () -> verifyInteractions(fixture),
          () -> verifyAbandonment(fixture));
    }
  }

  private void verifyJobs(Fixture fixture) throws Exception {
    var cli = fixture.cli();
    Long start =
        jdbc.queryForObject(
            "select id from harness_entry where session_id = ? and kind = 'TURN_START'",
            Long.class,
            cli.sessionId());
    Long job =
        shellJob(
            cli,
            cli.threadId(),
            start,
            "echo $$ > control-job.pid.tmp && mv control-job.pid.tmp control-job.pid; "
                + "while [ ! -f control-job-release ]; do sleep 0.1; done");
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(WorkTargetType.JOB, UUID.randomUUID(), Duration.ofMinutes(2), nodeId)
                    .orElseThrow());
    assertEquals(job, claim.target().id());
    assertEquals(ProcessResult.STARTED, shellJobs.process(claim));
    Path marker = cli.workdir().resolve("control-job.pid");
    try {
      await(() -> Files.isRegularFile(marker), "shell job did not start on the Daemon");
      long process = Long.parseLong(Files.readString(marker).trim());
      var listing = cli.ok("thread", "jobs");
      assertEquals(cli.threadId().toString(), listing.path("threadId").asString());
      assertEquals(cli.controlId().toString(), listing.path("controlId").asString());
      var row = jobRow(listing, job);
      assertEquals("RUNNING", row.path("status").asString());
      assertTrue(row.path("canCancel").asBoolean());

      var foreign = waiting(fixture, fixture.space(), AGENT_OWNER, fixture.targetAgent(), false);
      Long foreignJob = shellJob(cli, foreign.thread(), foreign.start(), "true");
      var otherActor = cli.ok("thread", "jobs", foreign.thread().toString());
      assertFalse(otherActor.hasNonNull("controlId"), otherActor::toString);
      assertFalse(jobRow(otherActor, foreignJob).path("canCancel").asBoolean());
      rejected(cli, "FORBIDDEN", cancel(foreign.thread(), foreign.control(), foreignJob));
      assertEquals(
          ShellJobStatus.READY,
          store.readSnapshot(tx -> tx.shellJobs().find(foreignJob).orElseThrow().status()));
      var otherSpace =
          waiting(fixture, fixture.otherSpace(), fixture.actor(), fixture.targetAgent(), false);
      rejected(cli, "FORBIDDEN", "thread", "jobs", otherSpace.thread().toString());
      rejected(cli, "TURN_TARGET_INACTIVE", cancel(cli.threadId(), foreign.control(), job));
      assertTrue(ProcessHandle.of(process).map(ProcessHandle::isAlive).orElse(false));

      assertEquals(
          "ACCEPTED",
          cli.ok(cancel(cli.threadId(), cli.controlId(), job)).path("status").asString());
      await(() -> jobReceipt(cli, job) != null, "cancelled job did not deliver its receipt");
      assertEquals(JobStatus.CANCELLED, jobReceipt(cli, job).status());
      await(
          () -> ProcessHandle.of(process).map(p -> !p.isAlive()).orElse(true),
          "Daemon shell survived cancellation");
      assertFalse(threadStopped(cli.threadId()), "cancelling a Job must not stop its parent");
    } finally {
      Files.createFile(cli.workdir().resolve("control-job-release"));
    }
  }

  private void verifyInteractions(Fixture fixture) throws Exception {
    var cli = fixture.cli();
    var self = waiting(fixture, fixture.space(), fixture.actor(), fixture.sourceAgent(), false);
    var foreign = waiting(fixture, fixture.space(), AGENT_OWNER, fixture.targetAgent(), false);
    var foreignQuestion =
        waiting(fixture, fixture.space(), AGENT_OWNER, fixture.targetAgent(), true);
    var otherSpace =
        waiting(fixture, fixture.otherSpace(), fixture.actor(), fixture.targetAgent(), true);
    var allow = ownWait(fixture, false);
    var deny = ownWait(fixture, false);
    var answer = ownWait(fixture, true);
    var decline = ownWait(fixture, true);

    assertTrue(pending(cli, self).isEmpty());
    assertTrue(pending(cli, foreign).isEmpty());
    rejected(cli, "FORBIDDEN", "thread", "interactions", otherSpace.thread().toString());
    rejected(cli, "FORBIDDEN", interaction("approve", self, UUID.randomUUID()));
    rejected(cli, "FORBIDDEN", interaction("deny", foreign, UUID.randomUUID()));
    rejected(
        cli,
        "FORBIDDEN",
        interaction("answer", otherSpace, UUID.randomUUID(), "--answers", ANSWERS));
    rejected(cli, "FORBIDDEN", interaction("decline", foreignQuestion, UUID.randomUUID()));
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool(self).status());
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool(foreign).status());
    assertEquals(ToolInvocationStatus.WAITING_INPUT, tool(otherSpace).status());
    assertEquals(ToolInvocationStatus.WAITING_INPUT, tool(foreignQuestion).status());

    for (Wait target : List.of(allow, deny, answer, decline)) {
      var items = pending(cli, target);
      assertEquals(1, items.size(), items::toString);
      assertEquals(target.tool().toString(), items.get(0).path("interactionId").asString());
      assertEquals(
          target.equals(answer) || target.equals(decline) ? "INPUT" : "APPROVAL",
          items.get(0).path("type").asString());
    }
    verifyDecision(fixture, "approve", allow, ToolApprovalDecision.ALLOWED);
    verifyDecision(fixture, "deny", deny, ToolApprovalDecision.DENIED);
    verifyInput(fixture, "answer", answer, ANSWERS, "--answers", ANSWERS);
    verifyInput(fixture, "decline", decline, "{\"declined\":true}");
  }

  private void verifyAbandonment(Fixture fixture) throws Exception {
    var cli = fixture.cli();
    var target =
        seedTurn(
            fixture,
            fixture.space(),
            fixture.actor(),
            fixture.targetAgent(),
            Boundary.USER_MESSAGE);
    var foreign =
        seedTurn(
            fixture, fixture.space(), AGENT_OWNER, fixture.targetAgent(), Boundary.USER_MESSAGE);
    Long exit = registerExit(target);
    Long foreignExit = registerExit(foreign);
    rejected(cli, "EXIT_ABANDON_NOT_APPLICABLE", abandon(target, exit, version(target.thread())));
    runtime.stopRoot(target.thread());
    runtime.stopRoot(foreign.thread());
    assertTrue(threadStopped(target.thread()));
    long version = version(target.thread());
    rejected(cli, "STALE_VERSION", abandon(target, exit, version - 1));
    rejected(cli, "FORBIDDEN", abandon(foreign, foreignExit, version(foreign.thread())));
    rejected(cli, "FORBIDDEN", abandon(target, foreignExit, version));
    assertEquals(ExecutionExitState.UNCONFIRMED, exitFact(exit).state());
    assertEquals(ExecutionExitState.UNCONFIRMED, exitFact(foreignExit).state());

    var request = abandon(target, exit, version);
    var accepted = cli.ok(request);
    assertEquals("ACCEPTED", accepted.path("status").asString());
    assertEquals(exit.toString(), accepted.path("executionId").asString());
    var abandoned = exitFact(exit);
    assertEquals(ExecutionExitState.ABANDONED, abandoned.state());
    assertNull(abandoned.confirmedAt());
    assertTrue(threadStopped(target.thread()));
    assertEquals(version + 1, version(target.thread()));
    assertEquals(accepted, cli.ok(request));
    assertEquals(abandoned, exitFact(exit));
    assertEquals(version + 1, version(target.thread()));
    assertEquals(ExecutionExitState.UNCONFIRMED, exitFact(foreignExit).state());
  }

  private void verifyDecision(
      Fixture fixture, String command, Wait target, ToolApprovalDecision decision)
      throws Exception {
    UUID key = UUID.randomUUID();
    var cli = fixture.cli();
    assertEquals(
        decision.name(), cli.ok(interaction(command, target, key)).path("status").asString());
    var approval = tool(target).approval();
    assertEquals(decision, approval.decision());
    assertEquals(fixture.actor(), approval.actorId());
    assertEquals(key, approval.decisionId());
    assertTrue(pending(cli, target).isEmpty());
  }

  private void verifyInput(
      Fixture fixture, String command, Wait target, String expected, String... extra)
      throws Exception {
    UUID key = UUID.randomUUID();
    var cli = fixture.cli();
    var request = interaction(command, target, key, extra);
    var accepted = cli.ok(request);
    assertEquals("ACCEPTED", accepted.path("status").asString());
    var stored = tool(target);
    assertEquals(ToolInvocationStatus.SUCCEEDED, stored.status());
    assertEquals(fixture.actor(), stored.inputReceipt().actorId());
    assertEquals(key, stored.inputReceipt().submissionId());
    assertEquals(
        cli.json().readTree(expected),
        cli.json().readTree(((JsonResultContent) stored.result().contents().getFirst()).json()));
    assertTrue(pending(cli, target).isEmpty());
  }

  private Wait ownWait(Fixture fixture, boolean input) {
    return waiting(fixture, fixture.space(), fixture.actor(), fixture.targetAgent(), input);
  }

  private Wait waiting(Fixture fixture, Long space, Long actor, Long agent, boolean input) {
    return seedTurn(fixture, space, actor, agent, input ? Boundary.INPUT : Boundary.APPROVAL);
  }

  // Build a frozen turn without running a model. Interaction targets additionally need a tool call.
  private Wait seedTurn(Fixture fixture, Long space, Long actor, Long agent, Boundary boundary) {
    var cli = fixture.cli();
    Long session = nextId();
    Long thread = nextId();
    var settings = new BranchSettings(agent, StoreTestSupport.branchSettings().execution());
    runtime.createSession(
        session,
        thread,
        "Thread control",
        settings,
        null,
        ignored -> {},
        AcceptancePreflight.IDENTITY);
    jdbc.update(
        """
        insert into chat_space_session (workspace_mode, group_id, space_id, session_id, position,
           environment_id, cwd, created_by_user_id)
        select 'EXISTING', g.id, g.space_id, ?,
           (select coalesce(max(s.position)+1, 0) from chat_space_session s where s.group_id=g.id),
           ?, ?, ? from chat_space_group g where g.space_id=? and g.kind='ROOT'
        """,
        session,
        cli.environment().value(),
        cli.workdir().toString(),
        actor,
        space);
    return store.transaction(
        tx -> {
          var state = tx.threads().lock(thread).orElseThrow();
          var identity =
              new TurnIdentity(
                  tx.nextId(),
                  actor,
                  space,
                  new TurnIdentity.AgentRef(agent, AGENT_OWNER, "builtin"),
                  new TurnIdentity.Placement(
                      cli.environment().value(), fixture.actor(), cli.workdir().toString()),
                  List.of(),
                  tx.freezeAuthorizationEpoch());
          var now = tx.now();
          Long start = tx.nextId();
          Long user = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      session,
                      state.headEntryId(),
                      new TurnStartPayload(TurnStartReason.INPUT, settings, thread, identity),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      user,
                      session,
                      start,
                      new MessagePayload(AgentMessage.user("Review"), null, null),
                      now));
          if (boundary == Boundary.USER_MESSAGE) {
            tx.threads().update(state.advanceHead(user, now));
            return new Wait(thread, start, identity.controlId(), null);
          }
          Long assistant = tx.nextId();
          boolean input = boundary == Boundary.INPUT;
          String name = input ? "ask_user" : "shell";
          String args =
              input
                  ? """
          {"questions":[{"question":"Which release?","options":[{"label":"stable"},{"label":"canary"}]}]}
          """
                      .strip()
                  : "{}";
          var call = new ToolCall("review-call", name, args);
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      session,
                      user,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(new ToolCallMessageContent(call.id(), name, name, args))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1, 1, 0, 0, Map.of(), null, null)),
                          null),
                      now));
          var binding =
              new ToolBinding(
                  new AgentToolDefinition(
                      new ToolDescriptor(
                          name,
                          "Review step",
                          name,
                          new InputSchema("arguments", Map.of(), Set.of(), true),
                          ToolSideEffect.READ_ONLY,
                          Duration.ofSeconds(30)),
                      ToolVisibility.SELECTABLE),
                  EnvironmentSupport.NONE,
                  null,
                  null,
                  null);
          Long id = tx.nextId();
          var ready =
              new ToolInvocation(
                  id,
                  thread,
                  start,
                  assistant,
                  0,
                  call,
                  binding,
                  ToolInvocationStatus.READY,
                  0,
                  null,
                  null,
                  null,
                  now,
                  now,
                  null);
          tx.tools().insert(List.of(ready));
          tx.tools()
              .update(
                  List.of(
                      input
                          ? ready.requestInput(now)
                          : ready.requestApproval("Review", null, now)));
          tx.threads().update(state.advanceHead(assistant, now));
          return new Wait(thread, start, identity.controlId(), id);
        });
  }

  private Long shellJob(RealExecutionCli cli, Long thread, Long start, String command) {
    return store.transaction(
        tx -> {
          tx.threads().lock(thread).orElseThrow();
          Long job = tx.nextId();
          var now = tx.now();
          StoreTestSupport.registerShellJob(
              tx,
              new ShellJob(
                  job,
                  thread,
                  start,
                  cli.environment(),
                  job.toString(),
                  "CLI cancellation",
                  cli.json()
                      .writeValueAsString(
                          Map.of("command", command, "workdir", cli.workdir().toString())),
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  now,
                  now,
                  null,
                  null,
                  now.plusSeconds(90)));
          return job;
        });
  }

  private JobReceipt jobReceipt(RealExecutionCli cli, Long job) {
    return jdbc
        .queryForList(
            """
        select (case when c.applied_entry_id is null then c.payload else e.payload end) ->> 'job'
        from harness_thread_command c
        left join harness_entry e on e.id = c.applied_entry_id
        where c.key_kind = 'JOB_RESULT' and c.idempotency_key = ? and c.kind = 'NOTIFICATION'
        """,
            String.class,
            CommandKeyKind.JOB_RESULT.forInvocation(job))
        .stream()
        .findFirst()
        .map(json -> cli.json().readValue(json, JobReceipt.class))
        .orElse(null);
  }

  private Long registerExit(Wait target) {
    return store.transaction(
        tx -> {
          tx.threads().lock(target.thread()).orElseThrow();
          return ExecutionExitLedger.register(
                  tx,
                  tx.nextId(),
                  target.thread(),
                  tx.nextId(),
                  1,
                  UUID.randomUUID(),
                  ExecutionExitKind.TOOL,
                  null,
                  null,
                  target.start())
              .executionId();
        });
  }

  private ExecutionExitFact exitFact(Long execution) {
    return store.readSnapshot(tx -> tx.exits().find(execution).orElseThrow());
  }

  private long version(Long thread) {
    return store.readSnapshot(tx -> tx.threads().find(thread).orElseThrow().version());
  }

  private boolean threadStopped(Long thread) {
    return store.readSnapshot(
        tx -> tx.threads().find(thread).orElseThrow().executionControl().isStopped());
  }

  private ToolInvocation tool(Wait target) {
    return store.readSnapshot(tx -> tx.tools().find(target.tool()).orElseThrow());
  }

  private static JsonNode pending(RealExecutionCli cli, Wait target) throws Exception {
    var reply = cli.ok("thread", "interactions", target.thread().toString());
    assertEquals(target.thread().toString(), reply.path("rootThreadId").asString());
    assertTrue(reply.path("items").isArray(), reply::toString);
    return reply.path("items");
  }

  private static JsonNode jobRow(JsonNode listing, Long job) {
    return listing
        .path("jobs")
        .valueStream()
        .filter(item -> job.toString().equals(item.path("jobId").asString()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing job " + job + ": " + listing));
  }

  private static String[] cancel(Long thread, Long control, Long job) {
    return new String[] {
      "thread",
      "cancel-job",
      thread.toString(),
      "--control",
      control.toString(),
      "--job",
      job.toString()
    };
  }

  private static String[] abandon(Wait target, Long execution, long version) {
    return new String[] {
      "thread",
      "abandon",
      target.thread().toString(),
      "--execution",
      execution.toString(),
      "--expect-version",
      Long.toString(version)
    };
  }

  private static String[] interaction(String command, Wait target, UUID key, String... extra) {
    var args =
        new ArrayList<>(
            List.of(
                "thread",
                command,
                target.thread().toString(),
                "--interaction",
                target.tool().toString(),
                "--key",
                key.toString()));
    args.addAll(List.of(extra));
    return args.toArray(String[]::new);
  }

  private static void rejected(RealExecutionCli cli, String code, String... command)
      throws Exception {
    var failure = cli.run(command);
    assertTrue(failure.error(), () -> command[1] + " unexpectedly succeeded: " + failure.text());
    failure.assertCapabilityFailure();
    var message = failure.text();
    // process.exec preserves JSON output and adds its own exit-code trailer on failure.
    assertTrue(
        message.contains("[Command exited with code 1.]"), () -> command[1] + ": " + message);
    String diagnostic =
        message
            .lines()
            .filter(line -> line.startsWith("{"))
            .findFirst()
            .orElseThrow(() -> new AssertionError(command[1] + ": " + message));
    var body = cli.json().readTree(diagnostic);
    assertEquals(code, body.path("code").asString(), () -> command[1] + ": " + message);
    assertEquals("NOT_STARTED", body.path("outcome").asString(), body::toString);
  }

  private static void await(BooleanSupplier condition, String message) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(condition.getAsBoolean(), message);
  }

  private record Fixture(
      RealExecutionCli cli,
      Long actor,
      Long space,
      Long otherSpace,
      Long sourceAgent,
      Long targetAgent) {}

  private enum Boundary {
    USER_MESSAGE,
    APPROVAL,
    INPUT
  }

  private record Wait(Long thread, Long start, Long control, @Nullable Long tool) {}
}
