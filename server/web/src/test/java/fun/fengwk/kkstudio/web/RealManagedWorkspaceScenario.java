package fun.fengwk.kkstudio.web;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.beans.BeanUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceMerges;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/** Saved Git state and product effects observed through a separate live execution. */
final class RealManagedWorkspaceScenario {
  private static final String MERGE_FILE = "source-change.txt";
  private static final String MERGE_CONTENT = "live source delta\n";
  private final EnvironmentExecProcessIntegrationTest fixture;
  private final StudioAccountService.Login login;
  private final ChatSpaceService spaces;
  private final JdbcTemplate jdbc;
  private final HarnessStore store;
  private final Long agent;
  private final Long space;

  RealManagedWorkspaceScenario(
      EnvironmentExecProcessIntegrationTest fixture,
      StudioAccountService accounts,
      ChatSpaceService spaces,
      JdbcTemplate jdbc,
      HarnessStore store,
      Long agent) {
    this.fixture = fixture;
    this.login =
        accounts.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.store = store;
    this.agent = agent;
    this.space = createSpace();
  }

  void checkpointsAndDiff(Path temp) throws Exception {
    try (var cli = open(temp)) {
      var source = createManaged(cli, space);
      Path cwd = source.cwd();
      Files.writeString(cwd.resolve("edit.txt"), "first\n");
      Files.writeString(cwd.resolve("remove.txt"), "old\n");
      String first = commit(cwd);
      Long firstEnd = appendClosedTurn(source, "first history");
      recordCheckpoint(source, firstEnd, first);
      Files.writeString(cwd.resolve("edit.txt"), "second\n");
      Files.delete(cwd.resolve("remove.txt"));
      Files.writeString(cwd.resolve("add.txt"), "new\n");
      String second = commit(cwd);
      Long secondEnd = appendClosedTurn(source, "second history");
      recordCheckpoint(source, secondEnd, second);
      Files.writeString(cwd.resolve("live-only.txt"), "not a checkpoint\n");

      String thread = source.thread().toString();
      assertEquals(second, cli.ok("workspace", "inspect", thread).path("commit").asText());
      assertEquals(first, checkpoint(cli, thread, firstEnd));
      assertEquals(second, checkpoint(cli, thread, secondEnd));
      var diff =
          cli.ok(
              "workspace",
              "diff",
              thread,
              "--from",
              firstEnd.toString(),
              "--to",
              secondEnd.toString());
      assertEquals(first, diff.path("fromCommit").asText());
      assertEquals(second, diff.path("toCommit").asText());
      assertEquals(3, diff.path("changes").size());
      assertEquals(
          Set.of("add.txt:ADDED", "edit.txt:MODIFIED", "remove.txt:DELETED"), changes(diff));
      assertEquals("second", git(cwd, "show", second + ":edit.txt"));
      assertEquals("not a checkpoint\n", Files.readString(cwd.resolve("live-only.txt")));
      rejected(
          cli,
          "INVALID_ARGUMENTS",
          "workspace",
          "checkpoint",
          thread,
          "--entry",
          nextId().toString());
      rejected(
          cli,
          "FORBIDDEN",
          "workspace",
          "diff",
          createManaged(cli, createSpace()).thread().toString(),
          "--from",
          firstEnd.toString(),
          "--to",
          secondEnd.toString());
      assertEquals(second, git(cwd, "rev-parse", "HEAD"));
    }
  }

  void rebuild(Path temp) throws Exception {
    try (var cli = open(temp)) {
      var source = createManaged(cli, space);
      Path cwd = source.cwd();
      String thread = source.thread().toString();
      rejected(
          cli,
          "FORBIDDEN",
          "workspace",
          "rebuild",
          createManaged(cli, createSpace()).thread().toString());
      rejected(cli, "WORKSPACE_NOT_INVALIDATED", "workspace", "rebuild", thread);

      Path file = cwd.resolve("preserve.txt");
      Files.writeString(file, "unsaved live contents\n");
      Path gitfile = cwd.resolve(".git");
      Files.delete(gitfile);
      var preview = cli.ok("workspace", "rebuild", thread);
      assertEquals("WORKTREE_GIT_FILE_MISSING", preview.path("reason").asText());
      assertEquals(thread, preview.path("threadId").asText());
      assertEquals(source.session().toString(), preview.path("sessionId").asText());
      assertEquals(cli.environment().toString(), preview.path("environmentId").asText());
      assertEquals(cwd.toString(), preview.path("cwd").asText());
      assertEquals(1, preview.path("threads").size());
      assertEquals(thread, preview.path("threads").get(0).asText());
      assertFalse(Files.exists(gitfile));
      rejected(
          cli,
          "WORKSPACE_CONFIRMATION_REQUIRED",
          "workspace",
          "rebuild",
          thread,
          "--confirmation",
          UUID.randomUUID().toString());
      assertFalse(Files.exists(gitfile));

      String token = UUID.fromString(preview.path("confirmation").asText()).toString();
      var rebuilt = cli.ok("workspace", "rebuild", thread, "--confirmation", token);
      String baseline = rebuilt.path("commit").asText();
      assertNotEquals(source.initialCommit(), baseline);
      assertEquals(baseline, git(cwd, "rev-parse", "HEAD"));
      assertEquals("unsaved live contents", git(cwd, "show", baseline + ":preserve.txt"));
      assertEquals("unsaved live contents\n", Files.readString(file));
      rejected(
          cli,
          "WORKSPACE_NOT_INVALIDATED",
          "workspace",
          "rebuild",
          thread,
          "--confirmation",
          token);
      assertEquals(baseline, git(cwd, "rev-parse", "HEAD"));
    }
  }

  void fork(Path temp) throws Exception {
    assertEquals(1, jdbc.update("update agent set allow_delegation = true where id = ?", agent));
    try (var cli = open(temp)) {
      var source = createManaged(cli, space);
      Long cut = appendClosedTurn(source, "visible before the fork cut");
      recordCheckpoint(source, cut, source.initialCommit());
      Files.writeString(source.cwd().resolve("source-only.txt"), "source file\n");
      String originalCommit = commit(source.cwd());
      Long tail = appendClosedTurn(source, "not copied after the fork cut");
      recordCheckpoint(source, tail, originalCommit);
      String key = UUID.randomUUID().toString();
      rejected(
          cli, "FORBIDDEN", forkArgs(cli, createManaged(cli, createSpace()).thread(), cut, key));
      rejected(
          cli,
          "INVALID_TURN_END",
          forkArgs(cli, source.thread(), nextId(), UUID.randomUUID().toString()));
      assertEquals(2, sessionCount());

      String[] args = forkArgs(cli, source.thread(), cut, key);
      var created = cli.ok(args);
      Long session = Long.valueOf(created.path("sessionId").asText());
      Long thread = Long.valueOf(created.path("threadId").asText());
      assertNotEquals(source.session(), session);
      assertEquals(created, cli.ok(args));
      assertEquals(3, sessionCount());
      var forked = workspace(session, thread);
      assertNotEquals(source.cwd(), forked.cwd());
      assertFalse(Files.exists(forked.cwd().resolve("source-only.txt")));
      assertEquals("", git(forked.cwd(), "ls-tree", "--name-only", "HEAD"));
      assertEquals(originalCommit, git(source.cwd(), "rev-parse", "HEAD"));
      assertEquals(List.of("visible before the fork cut"), messages(session));
      assertEquals(
          List.of("visible before the fork cut", "not copied after the fork cut"),
          messages(source.session()));
      assertEquals(
          tail,
          jdbc.queryForObject(
              "select head_entry_id from harness_thread where id = ?",
              Long.class,
              source.thread()));
    }
  }

  void merge(
      Path temp,
      ChatSpaceMerges merges,
      HarnessWorkDispatcher dispatcher,
      SystemSettingsService settings)
      throws Exception {
    assertEquals(1, jdbc.update("update agent set tools = array['write'] where id = ?", agent));
    try (var cli = open(temp)) {
      var target = createManaged(cli, space);
      Long cut = appendClosedTurn(target, "common history");
      recordCheckpoint(target, cut, target.initialCommit());
      var source = branch(cli, target, cut);
      Files.writeString(source.cwd().resolve("source-change.txt"), "source delta\n");
      String sourceCommit = commit(source.cwd());
      Long sourceHead = appendClosedTurn(source, "source history not to be joined");
      Long targetHead = appendClosedTurn(target, "target history");
      recordCheckpoint(source, sourceHead, sourceCommit);
      recordCheckpoint(target, targetHead, target.initialCommit());

      var outsider = createManaged(cli, createSpace());
      rejected(cli, "FORBIDDEN", mergeArgs(outsider, cut, target, targetHead, UUID.randomUUID()));
      rejected(cli, "HEAD_CHANGED", mergeArgs(source, cut, target, targetHead, UUID.randomUUID()));
      assertEquals(0, mergeCount());

      UUID key = UUID.randomUUID();
      String[] command = mergeArgs(source, sourceHead, target, targetHead, key);
      var accepted = cli.ok(command).path("merge");
      Long id = Long.valueOf(accepted.path("id").asText());
      assertEquals("PREPARING", accepted.path("status").asText());
      assertEquals(accepted, cli.ok(command).path("merge"));
      assertEquals(1, mergeCount());
      assertEquals(
          Set.of(source.thread(), target.thread()),
          Set.copyOf(
              jdbc.queryForList(
                  "select thread_id from chat_space_thread_operation where operation_id = ?",
                  Long.class,
                  id)));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'WORKSPACE_MERGE' and target_id = ?",
              Integer.class,
              id));
      // Prepare the merge against the current source worktree, not just its saved checkpoint.
      Files.writeString(source.cwd().resolve(MERGE_FILE), MERGE_CONTENT);
      var claim = merges.claim().orElseThrow();
      assertEquals(id, claim.targetId());
      merges.dispatch(claim);
      var status = merges.status(login.user().id(), space, target.thread());
      var prepared = status.active();
      assertNotNull(prepared, status::toString);
      assertEquals(id, prepared.id());
      assertEquals(ChatSpaceMergeStatus.EXECUTING, prepared.status(), status::toString);
      assertNotEquals(sourceCommit, prepared.sourceCommit());
      assertEquals(
          "live source delta",
          git(source.cwd(), "show", prepared.sourceCommit() + ":source-change.txt"));
      assertEquals(target.initialCommit(), prepared.targetBefore());
      assertEquals(target.initialCommit(), git(target.cwd(), "rev-parse", "HEAD"));
      assertMergeMaterials(
          target.cwd().resolve(".kk-studio/temp"),
          cli,
          prepared.sourceCommit(),
          prepared.targetBefore());
      UUID commandKey =
          jdbc.queryForObject(
              "select idempotency_key from harness_thread_command where thread_id = ? and key_kind = 'MERGE' and applied_entry_id is null and cancelled_at is null",
              UUID.class,
              target.thread());
      assertNotNull(commandKey);
      assertFalse(Files.exists(target.cwd().resolve("source-change.txt")));
      assertEquals(
          targetHead,
          jdbc.queryForObject(
              "select head_entry_id from harness_thread where id = ?",
              Long.class,
              target.thread()));
      completeMerge(
          cli, merges, dispatcher, settings, prepared, commandKey, source, sourceHead, target);
    }
  }

  private void completeMerge(
      RealExecutionCli cli,
      ChatSpaceMerges merges,
      HarnessWorkDispatcher dispatcher,
      SystemSettingsService settings,
      ChatSpaceMergeDTO prepared,
      UUID commandKey,
      Managed source,
      Long sourceHistoryHead,
      Managed target)
      throws Exception {
    String sourceHead = git(source.cwd(), "rev-parse", "HEAD");
    try (var provider =
        new LoopbackMergeProvider(
            cli.json(), () -> mergeCheckpoint(prepared.id(), commandKey, true))) {
      configureProvider(settings, provider.port());
      dispatcher.start();
      try {
        fixture.awaitPostCommitEffect(
            () ->
                jdbc.queryForObject(
                    "select exists(select 1 from harness_tool_invocation where thread_id = ? and status = 'WAITING_APPROVAL')",
                    Boolean.class,
                    target.thread()),
            "the merge turn did not request write approval");
        assertFalse(Files.exists(target.cwd().resolve(MERGE_FILE)));
        Long tool =
            jdbc.queryForObject(
                "select id from harness_tool_invocation where thread_id = ? and status = 'WAITING_APPROVAL'",
                Long.class,
                target.thread());
        rejected(
            cli,
            "FORBIDDEN",
            "thread",
            "approve",
            target.thread().toString(),
            "--interaction",
            tool.toString());
        Long control =
            jdbc.queryForObject(
                "select control_id from chat_space_merge where id = ?", Long.class, prepared.id());
        var approval =
            request(
                cli,
                "PUT",
                "/api/harness/threads/"
                    + target.thread()
                    + "/tool-invocations/"
                    + tool
                    + "/approval",
                Map.of(
                    "controlId",
                    control.toString(),
                    "decision",
                    "ALLOW",
                    "decisionId",
                    UUID.randomUUID().toString()));
        assertEquals("write", approval.path("toolName").asText());
        assertEquals("ALLOWED", approval.path("approval").path("decision").asText());
        fixture.awaitPostCommitEffect(
            () -> {
              var checkpoint = mergeCheckpoint(prepared.id(), commandKey, false);
              return checkpoint != null && checkpoint.commit() != null;
            },
            "the merge control did not reach a terminal turn end with a saved Git checkpoint");
        fixture.awaitExecutionTreeIdle(target.thread());
      } finally {
        dispatcher.stop();
      }
      assertEquals(2, provider.requests.get());
      // Sample the tool round when the real continuation enters the Provider: its boundary
      // has already moved off head. A checkpoint at that boundary does not mean merge completion.
      var toolRound = provider.toolRoundCheckpoint;
      assertNotNull(toolRound, "the continuation did not descend from the real tool turn end");
      assertEquals("COMPLETED", toolRound.outcome());
      assertTrue(toolRound.commit() != null || toolRound.unavailableReason() != null);
      assertNotEquals(toolRound.entryId(), toolRound.headEntryId());
    }

    fixture.awaitPostCommitEffect(
        () ->
            jdbc.queryForObject(
                "select available_at <= clock_timestamp() from durable_work where target_kind = 'WORKSPACE_MERGE' and target_id = ?",
                Boolean.class,
                prepared.id()),
        "the second merge work claim never became due");
    var claim = merges.claim().orElseThrow();
    assertEquals(prepared.id(), claim.targetId());
    merges.dispatch(claim);
    var status = merges.status(login.user().id(), space, target.thread());
    assertNull(status.active());
    var settled = status.last();
    assertNotNull(settled);
    assertEquals(prepared.id(), settled.id());
    assertEquals(ChatSpaceMergeStatus.COMPLETED, settled.status(), status::toString);
    assertNotNull(settled.targetAfter());
    assertNotEquals(prepared.targetBefore(), settled.targetAfter());
    assertEquals(settled.targetAfter(), git(target.cwd(), "rev-parse", "HEAD"));
    assertEquals(
        MERGE_CONTENT.strip(), git(target.cwd(), "show", settled.targetAfter() + ":" + MERGE_FILE));
    assertEquals(MERGE_CONTENT, Files.readString(target.cwd().resolve(MERGE_FILE)));
    assertEquals(sourceHead, git(source.cwd(), "rev-parse", "HEAD"));
    assertEquals(MERGE_CONTENT, Files.readString(source.cwd().resolve(MERGE_FILE)));
    assertEquals(
        sourceHistoryHead,
        jdbc.queryForObject(
            "select head_entry_id from harness_thread where id = ?", Long.class, source.thread()));
    var terminalCheckpoint = mergeCheckpoint(settled.id(), commandKey, false);
    assertNotNull(terminalCheckpoint);
    assertEquals("COMPLETED", terminalCheckpoint.outcome());
    assertEquals(settled.targetAfter(), terminalCheckpoint.commit());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from harness_thread_command where thread_id = ? and key_kind = 'MERGE'",
            Integer.class,
            target.thread()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_thread_operation where operation_id = ?",
            Integer.class,
            settled.id()));
  }

  private MergeCheckpoint mergeCheckpoint(Long merge, UUID commandKey, boolean continues) {
    // The path links the exact applied merge command and its control to this TURN_END, even if
    // a later history entry advances head. Select the boundary before testing checkpoint readiness.
    return jdbc
        .query(
            """
            with recursive path as (
              select e.id, e.session_id, e.parent_entry_id, e.sequence, e.kind, e.payload, t.head_entry_id
              from chat_space_merge m
              join harness_thread t on t.id = m.target_thread_id and t.session_id = m.session_id
              join harness_entry e on e.id = t.head_entry_id and e.session_id = t.session_id
              where m.id = ?
              union all
              select p.id, p.session_id, p.parent_entry_id, p.sequence, p.kind, p.payload, c.head_entry_id
              from path c join harness_entry p
                on p.session_id = c.session_id and p.id = c.parent_entry_id and p.sequence < c.sequence
            )
            select e.id, e.head_entry_id, e.payload->>'outcome' as outcome, w.commit_id, w.unavailable_reason
            from chat_space_merge m
            join harness_thread_command c on c.thread_id = m.target_thread_id and c.key_kind = 'MERGE'
              and c.idempotency_key = ? and c.cancelled_at is null
            join path applied on applied.id = c.applied_entry_id
            join path s on s.kind = 'TURN_START' and s.payload->>'identity' = cast(m.control_id as text)
              and s.payload->>'ownerThreadId' = cast(m.target_thread_id as text)
            join path e on e.kind = 'TURN_END' and e.payload->>'turnStartEntryId' = cast(s.id as text)
              and e.sequence > applied.sequence
            left join workspace_checkpoint w on w.session_id = m.session_id
              and w.thread_id = m.target_thread_id and w.turn_end_entry_id = e.id
            where m.id = ? and (e.payload->>'continueModel')::boolean = ?
            order by e.sequence desc limit 1
            """,
            (rs, row) ->
                new MergeCheckpoint(
                    rs.getObject("id", Long.class),
                    rs.getObject("head_entry_id", Long.class),
                    rs.getString("outcome"),
                    rs.getString("commit_id"),
                    rs.getString("unavailable_reason")),
            merge,
            commandKey,
            merge,
            continues)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private record MergeCheckpoint(
      Long entryId, Long headEntryId, String outcome, String commit, String unavailableReason) {}

  private void configureProvider(SystemSettingsService settings, int port) {
    // Same loopback-only provider setup as ModelCallHandoverPostgresIntegrationTest.
    var current = settings.get();
    var update = new SystemSettingsUpdateDTO();
    BeanUtils.copyProperties(current, update);
    update.setExpectedVersion(current.getVersion());
    update.getBackendNetwork().setAllowedPrivateDestinations("127.0.0.1");
    settings.update(update);
    assertEquals(
        1,
        jdbc.update(
            """
        update provider p set base_url = ? from model m, agent a
        where p.id = m.provider_id and m.id = a.default_model_id and a.id = ? and m.upstream_model_id = 'acceptance-stub'
        """,
            "http://127.0.0.1:" + port + "/v1",
            agent));
  }

  private static void assertMergeMaterials(
      Path temp, RealExecutionCli cli, String sourceCommit, String base) throws Exception {
    List<Path> manifests;
    try (var files =
        Files.find(
            temp,
            4,
            (path, attributes) ->
                attributes.isRegularFile()
                    && "merge-manifest.json".equals(path.getFileName().toString()))) {
      manifests = files.toList();
    }
    assertEquals(1, manifests.size());
    var manifest = cli.json().readTree(Files.readString(manifests.getFirst()));
    assertEquals(sourceCommit, manifest.path("sourceCommit").asText());
    assertEquals(base, manifest.path("baseCommit").asText());
    assertEquals(base, manifest.path("targetCommit").asText());
    assertEquals(1, manifest.path("sourceChanges").size());
    assertEquals("source-change.txt", manifest.path("sourceChanges").get(0).path("path").asText());
    assertEquals("ADDED", manifest.path("sourceChanges").get(0).path("kind").asText());
    assertEquals(0, manifest.path("targetChanges").size());
    assertEquals(1, manifest.path("sourceSnapshots").size());
    var snapshot = manifest.path("sourceSnapshots").get(0);
    assertEquals("source-change.txt", snapshot.path("path").asText());
    assertEquals("MATERIALIZED", snapshot.path("status").asText());
    Path material = Path.of(snapshot.path("materialPath").asText()).toRealPath();
    assertTrue(material.startsWith(temp.toRealPath()), material.toString());
    assertEquals("live source delta\n", Files.readString(material));
  }

  private Managed branch(RealExecutionCli cli, Managed target, Long cut) throws Exception {
    var branch =
        post(
            cli,
            "/api/chat-spaces/" + space + "/threads/" + target.thread() + "/branches",
            Map.of(
                "title",
                "Managed sibling",
                "agentId",
                agent.toString(),
                "turnEndEntryId",
                cut.toString(),
                "useCurrentFiles",
                false,
                "contents",
                List.of(Map.of("type", "TEXT", "text", "Branch fixture"))));
    var source = workspace(target.session(), Long.valueOf(branch.path("threadId").asText()));
    // The shared fixture disables workers; remove the synthetic initial command before using
    // the Web-prepared Git worktree as an idle root. No model is run.
    assertEquals(
        1, jdbc.update("delete from harness_thread_command where thread_id = ?", source.thread()));
    assertEquals(target.initialCommit(), source.initialCommit());
    return source;
  }

  private int mergeCount() {
    return jdbc.queryForObject(
        "select count(*) from chat_space_merge where space_id = ?", Integer.class, space);
  }

  private static String[] mergeArgs(
      Managed from, Long fromHead, Managed to, Long toHead, UUID key) {
    return new String[] {
      "thread",
      "merge",
      "--from",
      from.thread().toString(),
      "--from-head",
      fromHead.toString(),
      "--to",
      to.thread().toString(),
      "--to-head",
      toHead.toString(),
      "--message",
      "Apply the source file change",
      "--key",
      key.toString()
    };
  }

  private Long createSpace() {
    return spaces.create(login.user().id(), "managed-" + UUID.randomUUID()).id();
  }

  private RealExecutionCli open(Path temp) throws Exception {
    return fixture.openRealCli(temp, login, space, agent, "managed-cli", "caller", null);
  }

  private Managed createManaged(RealExecutionCli cli, Long targetSpace) throws Exception {
    // Preparation via Web avoids coupling workspace checks to the CLI directory write commands.
    var body =
        Map.of(
            "title",
            "Managed fixture",
            "environmentId",
            cli.environment().toString(),
            "agentId",
            agent.toString(),
            "workspaceMode",
            "MANAGED");
    var result = post(cli, "/api/chat-spaces/" + targetSpace + "/sessions", body);
    return workspace(
        Long.valueOf(result.path("sessionId").asText()),
        Long.valueOf(result.path("threadId").asText()));
  }

  private JsonNode post(RealExecutionCli cli, String path, Map<String, ?> body) throws Exception {
    return request(cli, "POST", path, body);
  }

  private JsonNode request(RealExecutionCli cli, String method, String path, Map<String, ?> body)
      throws Exception {
    var request =
        HttpRequest.newBuilder(cli.studio().resolve(path))
            .timeout(Duration.ofSeconds(30))
            .header("Origin", cli.studio().toString())
            .header("Cookie", StudioBrowserSession.COOKIE + "=" + login.token())
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .method(
                method, HttpRequest.BodyPublishers.ofString(cli.json().writeValueAsString(body)))
            .build();
    var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return cli.json().readTree(response.body());
  }

  private Managed workspace(Long session, Long thread) {
    return jdbc.queryForObject(
        "select cwd, initial_commit from chat_space_thread_workspace where session_id = ? and thread_id = ?",
        (rs, row) ->
            new Managed(
                session, thread, Path.of(rs.getString("cwd")), rs.getString("initial_commit")),
        session,
        thread);
  }

  // The target has closed history but no model work. The live command is run by the separate
  // caller.
  private Long appendClosedTurn(Managed target, String text) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(target.thread()).orElseThrow();
          var now = tx.now();
          Long start = nextId();
          Long message = nextId();
          Long answer = nextId();
          Long end = nextId();
          var settings = tx.entries().loadBranchSettings(thread.headEntryId());
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      target.session(),
                      thread.headEntryId(),
                      new TurnStartPayload(TurnStartReason.INPUT, settings, target.thread()),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      message,
                      target.session(),
                      start,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.USER, List.of(new TextMessageContent(text))),
                          null,
                          null),
                      now));
          tx.entries()
              .insert(StoreTestSupport.assistantEntry(answer, target.session(), message, now));
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      target.session(),
                      answer,
                      new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null),
                      now));
          tx.threads().update(thread.advanceHead(end, now));
          return end;
        });
  }

  private void recordCheckpoint(Managed source, Long entry, String commit) {
    assertEquals(
        1,
        jdbc.update(
            """
            update workspace_checkpoint set commit_id = ?
            where session_id = ? and thread_id = ? and turn_end_entry_id = ?
              and commit_id is null and unavailable_reason is null
            """,
            commit,
            source.session(),
            source.thread(),
            entry));
  }

  private int sessionCount() {
    return jdbc.queryForObject(
        "select count(*) from chat_space_session where space_id = ?", Integer.class, space);
  }

  private List<String> messages(Long session) {
    return jdbc.queryForList(
        "select payload #>> '{message,contents,0,text}' from harness_entry "
            + "where session_id = ? and kind = 'MESSAGE' and payload #>> '{message,role}' = 'USER' "
            + "order by path_turn_count",
        String.class,
        session);
  }

  private static String[] forkArgs(RealExecutionCli cli, Long thread, Long entry, String key) {
    return new String[] {
      "session",
      "fork",
      thread.toString(),
      "--at",
      entry.toString(),
      "--title",
      "Forked history",
      "--environment",
      cli.environment().toString(),
      "--workspace-mode",
      "MANAGED",
      "--key",
      key
    };
  }

  private static String checkpoint(RealExecutionCli cli, String thread, Long end) throws Exception {
    return cli.ok("workspace", "checkpoint", thread, "--entry", end.toString())
        .path("commit")
        .asText();
  }

  private static Set<String> changes(JsonNode diff) {
    return StreamSupport.stream(diff.path("changes").spliterator(), false)
        .map(change -> change.path("path").asText() + ":" + change.path("kind").asText())
        .collect(Collectors.toSet());
  }

  private static void rejected(RealExecutionCli cli, String reason, String... args)
      throws Exception {
    var result = cli.run(args);
    assertTrue(result.error(), () -> "expected " + reason + ": " + result.text());
    result.assertCapabilityFailure();
    String output = result.text().strip();
    String exit = "[Command exited with code 1.]";
    assertTrue(output.endsWith(exit), output);
    var diagnostic = cli.json().readTree(output.substring(0, output.length() - exit.length()));
    assertEquals(reason, diagnostic.path("code").asText(), output);
    assertEquals("NOT_STARTED", diagnostic.path("outcome").asText(), output);
  }

  private static String commit(Path cwd) throws Exception {
    git(cwd, "add", "--", ".");
    git(cwd, "commit", "-m", "Saved workspace fixture");
    return git(cwd, "rev-parse", "HEAD");
  }

  private static String git(Path cwd, String... args) throws Exception {
    assertTrue(Files.isRegularFile(cwd.resolve(".git")), () -> "not a managed worktree: " + cwd);
    var argv =
        new ArrayList<>(
            List.of(
                "git",
                "-c",
                "user.name=Fixture",
                "-c",
                "user.email=fixture@example.invalid",
                "-c",
                "commit.gpgsign=false"));
    argv.addAll(List.of(args));
    var builder = new ProcessBuilder(argv).directory(cwd.toFile()).redirectErrorStream(true);
    builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
    builder
        .environment()
        .put("GIT_CONFIG_GLOBAL", cwd.resolve(".git-fixture-no-global-config").toString());
    builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    var process = builder.start();
    try {
      assertTrue(process.waitFor(15, TimeUnit.SECONDS), () -> "git timed out: " + List.of(args));
      String output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      assertEquals(0, process.exitValue(), output);
      return output;
    } finally {
      process.destroyForcibly();
    }
  }

  // Same OpenAI SSE tool-call/stop shape used by the repository's tool-card fixture.
  private static final class LoopbackMergeProvider implements AutoCloseable {
    private static final String CALL_ID = "fixture-merge-write";
    private final AtomicInteger requests = new AtomicInteger();
    private final HttpServer server;
    private final JsonMapper json;
    private final Supplier<MergeCheckpoint> observeToolRound;
    private volatile MergeCheckpoint toolRoundCheckpoint;

    LoopbackMergeProvider(JsonMapper json, Supplier<MergeCheckpoint> observeToolRound)
        throws IOException {
      this.json = json;
      this.observeToolRound = observeToolRound;
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/v1/chat/completions", this::respond);
      server.start();
    }

    int port() {
      return server.getAddress().getPort();
    }

    private void respond(HttpExchange exchange) throws IOException {
      try (exchange) {
        var request = json.readTree(exchange.getRequestBody().readAllBytes());
        int call = requests.incrementAndGet();
        var messages = request.path("messages");
        Map<String, ?> delta;
        String finish;
        if (call == 1
            && messages.toString().contains("merge-manifest.json")
            && StreamSupport.stream(request.path("tools").spliterator(), false)
                .anyMatch(tool -> "write".equals(tool.path("function").path("name").asText()))) {
          String arguments =
              json.writeValueAsString(Map.of("path", MERGE_FILE, "content", MERGE_CONTENT));
          delta =
              Map.of(
                  "role",
                  "assistant",
                  "tool_calls",
                  List.of(
                      Map.of(
                          "index",
                          0,
                          "id",
                          CALL_ID,
                          "type",
                          "function",
                          "function",
                          Map.of("name", "write", "arguments", arguments))));
          finish = "tool_calls";
        } else if (call == 2
            && StreamSupport.stream(messages.spliterator(), false)
                .anyMatch(
                    message ->
                        "tool".equals(message.path("role").asText())
                            && CALL_ID.equals(message.path("tool_call_id").asText()))) {
          toolRoundCheckpoint = observeToolRound.get();
          delta = Map.of("role", "assistant", "content", "Applied the source file change.");
          finish = "stop";
        } else {
          exchange.sendResponseHeaders(422, -1);
          return;
        }
        var chunk =
            Map.of(
                "id",
                "fixture-merge-" + call,
                "object",
                "chat.completion.chunk",
                "choices",
                List.of(Map.of("index", 0, "delta", delta, "finish_reason", finish)),
                "usage",
                Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2));
        byte[] body =
            ("data: " + json.writeValueAsString(chunk) + "\n\ndata: [DONE]\n\n")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      }
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }

  private record Managed(Long session, Long thread, Path cwd, String initialCommit) {}
}
