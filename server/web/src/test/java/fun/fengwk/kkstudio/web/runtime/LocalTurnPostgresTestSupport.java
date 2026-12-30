package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceScheduleDispatcher;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSchedules;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnExit;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnHistory;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnTerminal;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestIds;

import java.io.EOFException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Real PostgreSQL acceptance persists Local probe evidence for each product opening path. */
@Import(LocalTurnPostgresTestSupport.FakeEnvironmentConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
abstract class LocalTurnPostgresTestSupport extends WebPostgresTestSupport {
  @MockitoBean SkillRelay skillRelay;
  static final String RUNTIME_VERSION = "fixture-runtime-9.8.7";
  static final String NATIVE_SESSION_ID = "fixture-native-session";
  static final String LOCAL_TRUST_BOUNDARY = "Treat other Threads’ messages";
  static final String LOCAL_ENVIRONMENT =
      "<environment os=\"linux\" arch=\"amd64\" cwd=\"/work\"/>";
  final HttpClient http = HttpClient.newHttpClient();

  @LocalServerPort int port;
  @Autowired JdbcTemplate jdbc;
  @Autowired EchoModelGateway gateway;
  @Autowired SystemSettingsService systemSettings;
  @Autowired ObjectMapper json;

  @Autowired
  @Qualifier("nodeInstanceId")
  UUID nodeInstanceId;

  @Autowired HarnessStore store;
  @Autowired HarnessRuntime runtime;
  @Autowired AgentService agents;
  @Autowired ChatSpaceSessionCreation sessions;
  @Autowired ChatSpaceSchedules schedules;
  @Autowired ChatSpaceScheduleDispatcher scheduleDispatcher;
  @Autowired ChatSpaceService spaces;
  @Autowired StudioAccountService accounts;
  @Autowired ThreadProcessor threadProcessor;
  @Autowired ModelProcessor modelProcessor;
  @Autowired ToolProcessor toolProcessor;
  @Autowired DriverRegistry driverRegistry;
  @Autowired TempUploadReceiptService tempReceipts;
  @Autowired FakeEnvironmentLocalTurnClients localClients;
  @MockitoBean EnvironmentDaemonServer daemon;
  @MockitoSpyBean LocalTurnPreparation localPreparation;
  @MockitoBean ExecutionTempPublisher tempPublisher;

  @DynamicPropertySource
  static void fastWorkPoll(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.harness.dispatcher.poll-interval", () -> "20ms");
  }

  void submitCloud(Long thread, Long agent, String text) throws Exception {
    Long head =
        jdbc.queryForObject(
            "select head_entry_id from harness_thread where id=?", Long.class, thread);
    String body =
        json.writeValueAsString(
            Map.of(
                "expectedHeadEntryId",
                head,
                "agentId",
                agent,
                "contents",
                List.of(Map.of("type", "TEXT", "text", text))));
    var response =
        http.send(
            HttpRequest.newBuilder(
                    URI.create(origin() + "/api/harness/threads/" + thread + "/turns"))
                .header("Origin", origin())
                .header("Cookie", adminCookieHeader())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!gateway.started(text) && System.nanoTime() < deadline) {
      Thread.sleep(25);
    }
    assertTrue(gateway.started(text));
    while (runtime.getThreadSnapshot(thread).runtimeStatus() != ThreadRuntimeStatus.IDLE
        && System.nanoTime() < deadline) {
      Thread.sleep(25);
    }
    assertEquals(ThreadRuntimeStatus.IDLE, runtime.getThreadSnapshot(thread).runtimeStatus());
  }

  void assertPrivateSections(Long actor, Long space, Long session, Long thread) throws Exception {
    Long entry =
        jdbc.queryForObject(
            "select id from harness_entry where session_id=? and kind='SYSTEM' order by created_at desc limit 1",
            Long.class,
            session);
    String user = "platform-section-reader";
    Long member = accounts.create(user, "test-password", StudioRole.USER).id();
    spaces.putMember(actor, space, member, Role.MEMBER);
    String cookie =
        StudioBrowserSession.COOKIE + "=" + accounts.login(user, "test-password").token();
    for (String section : List.of("platform", "4-skills")) {
      String url =
          origin()
              + "/api/harness/sessions/"
              + session
              + "/entries/"
              + entry
              + "/system/"
              + section;
      var owner =
          http.send(
              HttpRequest.newBuilder(URI.create(url))
                  .header("Cookie", adminCookieHeader())
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, owner.statusCode(), owner.body());
      var denied =
          http.send(
              HttpRequest.newBuilder(URI.create(url)).header("Cookie", cookie).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(403, denied.statusCode(), denied.body());
    }
    var snapshot =
        http.send(
            HttpRequest.newBuilder(URI.create(origin() + "/api/harness/threads/" + thread))
                .header("Cookie", cookie)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, snapshot.statusCode(), snapshot.body());
    assertTrue(snapshot.body().contains("4-skills"));
    assertTrue(snapshot.body().contains("platform"));
    assertTrue(snapshot.body().contains("\"bytes\":"));
    assertFalse(snapshot.body().contains("changed skill description"));
    assertFalse(snapshot.body().contains(LOCAL_TRUST_BOUNDARY));
  }

  void assertBaseline(Long thread, int count) {
    var entries =
        store.transaction(
            tx -> {
              var state = tx.threads().find(thread).orElseThrow();
              return tx.entries().loadPath(state.headEntryId()).entries();
            });
    var systems = entries.stream().filter(e -> e.payload() instanceof SystemPayload).toList();
    assertEquals(count, systems.size());
    for (var entry : systems) {
      int index = entries.indexOf(entry);
      assertTrue(entries.get(index + 1).payload() instanceof HistoryStartPayload);
      var start = (HistoryStartPayload) entries.get(index + 1).payload();
      assertEquals(thread, start.ownerThreadId());
      assertEquals(entry.sessionId(), entries.get(index + 1).sessionId());
      var baseline = (SystemPayload) entry.payload();
      assertTrue(baseline.baseline());
      String platform = baseline.sections().get("platform");
      assertPlatformPrompt(platform);
      assertFalse(platform.contains(thread.toString()));
      assertFalse(platform.contains(entry.sessionId().toString()));
    }
  }

  static void assertPlatformPrompt(String prompt) {
    assertTrue(prompt.contains(LOCAL_TRUST_BOUNDARY), prompt);
    assertTrue(prompt.contains("`kk-cli space show`: Locate your public thread"), prompt);
    assertTrue(prompt.contains(LOCAL_ENVIRONMENT), prompt);
  }

  Long submitIdle(Long threadId, Long agent, String text) throws Exception {
    return submitIdle(threadId, agent, text, "null");
  }

  Long submitIdle(Long threadId, Long agent, String text, String override) throws Exception {
    Long currentHead =
        jdbc.queryForObject(
            "select head_entry_id from harness_thread where id = ?", Long.class, threadId);
    var response =
        http.send(
            HttpRequest.newBuilder(
                    URI.create(origin() + "/api/harness/threads/" + threadId + "/turns"))
                .header("Origin", origin())
                .header("Cookie", adminCookieHeader())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(
                            Map.of(
                                "expectedHeadEntryId", currentHead.toString(),
                                "agentId", agent.toString(),
                                "modelOverride", json.readTree(override),
                                "contents", List.of(Map.of("type", "TEXT", "text", text))))))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    Long controlId = Long.valueOf(json.readTree(response.body()).path("controlId").asString());
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      Long runId =
          jdbc.query(
              "select candidate.id from ("
                  + " select l.id from local_execution l join harness_entry e on e.id = l.launch_entry_id"
                  + " where l.thread_id = ? and e.payload ->> 'identity' = ?"
                  + " union all"
                  + " select x.execution_id from harness_execution_exit x join harness_entry e on e.id = x.turn_start_entry_id"
                  + " where x.thread_id = ? and x.kind = 'LOCAL_EXECUTION' and e.payload ->> 'identity' = ?"
                  + ") candidate limit 1",
              result -> result.next() ? result.getObject(1, Long.class) : null,
              threadId,
              controlId.toString(),
              threadId,
              controlId.toString());
      if (runId != null) {
        assertFalse(controlId.equals(runId));
        return runId;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Local execution did not allocate a run: " + controlId);
  }

  Long fixtureActor() {
    return jdbc.queryForObject(
        "select id from studio_user where username = ?",
        Long.class,
        WebAccountTestFixture.ADMIN_USERNAME);
  }

  ChatSpaceSessionCreatedDTO createOpening(
      Long actor, Long space, Long environment, Long agent, String text) {
    return sessions.create(
        actor,
        space,
        UUID.randomUUID(),
        new ChatSpaceSessionCreateDTO(
            "opening",
            null,
            environment,
            "/work",
            WorkspaceMode.EXISTING,
            agent,
            List.of(new TextDTO(text))));
  }

  Long latestTurn(Long threadId) {
    return jdbc.queryForObject(
        """
        select candidate.id from (
          select l.id, l.created_at from local_execution l where l.thread_id = ?
          union all
          select x.execution_id, x.created_at from harness_execution_exit x
            where x.thread_id = ? and x.kind = 'LOCAL_EXECUTION'
        ) candidate order by candidate.created_at desc limit 1
        """,
        Long.class,
        threadId,
        threadId);
  }

  void awaitThreadWorkCleared(Long threadId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      Integer workCount =
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
              Integer.class,
              threadId);
      if (workCount != null && workCount == 0) {
        return;
      }
      Thread.sleep(25);
    }
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId));
  }

  Long awaitTurnEnd(Long threadId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      Long turnEnd =
          jdbc.query(
              """
              select e.id from harness_execution_exit x
              join harness_entry start on start.id = x.turn_start_entry_id
              join harness_entry s on s.session_id = start.session_id and s.kind = 'TURN_START'
                and s.payload ->> 'identity' = start.payload ->> 'identity'
              join harness_entry e on e.kind = 'TURN_END'
                and (e.payload ->> 'turnStartEntryId')::bigint = s.id
              where x.thread_id = ? and x.kind = 'LOCAL_EXECUTION'
              order by x.created_at desc, e.sequence desc limit 1
              """,
              result -> result.next() ? result.getObject(1, Long.class) : null,
              threadId);
      if (turnEnd != null) {
        return turnEnd;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Local turn did not reach its durable end for thread " + threadId);
  }

  void awaitConfirmedExit(Long runId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      String state =
          jdbc.query(
              "select status from harness_execution_exit where execution_id = ?",
              result -> result.next() ? result.getString(1) : null,
              runId);
      Boolean deleted =
          jdbc.queryForObject(
              """
              select not exists(select 1 from local_execution where id = ?)
                and not exists(select 1 from durable_work where target_kind = 'LOCAL_EXECUTION' and target_id = ?)
              """,
              Boolean.class,
              runId,
              runId);
      if ("REMOTE_ACKNOWLEDGED".equals(state) && Boolean.TRUE.equals(deleted)) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Local turn exit was not confirmed and cleaned by the host: " + runId);
  }

  String origin() {
    return "http://127.0.0.1:" + port;
  }

  String awaitRuntimeEvidence(Long threadId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      String preparation =
          jdbc.query(
              "select b.preparation #>> '{local}' from local_thread_binding b join harness_thread t on t.id = b.thread_id where t.id = ?",
              result -> result.next() ? result.getString(1) : null,
              threadId);
      if (preparation != null) {
        var json = HarnessJson.STRICT_DECIMAL.readTree(preparation);
        assertEquals(RUNTIME_VERSION, json.path("runtimeVersion").asString());
        var capabilities = json.path("runtimeCapabilities");
        assertTrue(capabilities.path("answer").asBoolean());
        assertTrue(capabilities.path("compact").asBoolean());
        assertTrue(capabilities.path("nativeAgent").asBoolean());
        assertEquals("steer", capabilities.path("steer").asString());
        return json.path("runtimeVersion").asString();
      }
      Thread.sleep(25);
    }
    throw new AssertionError(
        "TURN_START with Local probe evidence was not persisted for thread " + threadId);
  }

  Long createLocalAgent(Long owner, Long environment) {
    jdbc.update(
        "insert into environment(id,owner_user_id,name,registration_token_hash,config) values (?,?,'Local preparation fixture',repeat('a',64),'{}'::jsonb)",
        environment,
        owner);
    var request = new AgentCreateDTO();
    request.setEnvironmentId(environment);
    request.setName("turn-preparation-local-fixture");
    request.setDriver("local");
    request.setRuntime("claude");
    request.setNativeAgent("fixture-profile");
    request.setTools(List.of());
    request.setSkillIds(List.of());
    request.setLaunchArgs(List.of());
    return agents.createAgent(owner, request).getId();
  }

  void insertFixture(
      Long actor,
      Long environment,
      UUID daemon,
      UUID node,
      UUID generation,
      Long space,
      Long agent) {
    jdbc.update(
        "insert into environment_connection(environment_id,cluster_node_id,lease_token,daemon_instance_id,route_generation,daemon_public_key,status,ready_metadata,last_seen_at,lease_until) values (?, ?, gen_random_uuid(), ?, ?, decode(repeat('01',32),'hex'), 'READY', '{\"daemonVersion\":\"fixture-daemon\",\"hostInfo\":{\"operatingSystem\":\"linux\",\"timeZone\":\"UTC\",\"userName\":\"fixture\",\"homeDirectory\":\"/srv/fixture-home\",\"tempDirectory\":\"/tmp\",\"architecture\":\"amd64\"}}'::jsonb, statement_timestamp(), statement_timestamp() + interval '1 hour')",
        environment,
        node,
        daemon,
        generation);
    jdbc.update("insert into chat_space(id,title) values (?, 'Turn preparation fixture')", space);
    WebTestIds.groups(jdbc, space);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        "insert into chat_space_environment(space_id,environment_id,shared_by_user_id) values (?,?,?)",
        space,
        environment,
        actor);
    jdbc.update(
        "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (?,?,?)",
        space,
        agent,
        actor);
  }

  // The host owner answers every directory probe (session creation, Fork, turn) for /work.
  void stubDirectoryProbe(Long environment, UUID daemonId) {
    when(daemon.invokeOnReadyInstance(
            eq(EnvironmentId.of(environment)), eq(daemonId), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
              EnvironmentCapabilityExecutionListener listener = invocation.getArgument(3);
              if (request.descriptor().id().equals(EnvironmentCapabilityIds.AGENT_CONTEXT)) {
                listener.onComplete(
                    new EnvironmentCapabilityResult(
                        request.call().id(), List.of(), false, "{\"skills\":[],\"rules\":[]}"));
                return mock(EnvironmentCapabilityExecutionHandle.class);
              }
              assertEquals(EnvironmentCapabilityIds.FS_READ, request.descriptor().id());
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(
                          new TextResultContent(
                              "path: /work\nkind: directory\n\n[Showing 0 entries of 0.]")),
                      false,
                      "{\"kind\":\"directory\"}"));
              return mock(EnvironmentCapabilityExecutionHandle.class);
            });
  }

  @TestConfiguration
  static class FakeEnvironmentConfiguration {
    @Bean
    @Primary
    EchoModelGateway platformContextGateway() {
      return new EchoModelGateway();
    }

    @Bean
    @Primary
    FakeEnvironmentLocalTurnClients localTurnClients() {
      return new FakeEnvironmentLocalTurnClients();
    }
  }

  static final class FakeEnvironmentLocalTurnClients {
    final AtomicInteger probeCount = new AtomicInteger();
    final AtomicBoolean probedInsideTransaction = new AtomicBoolean();
    final Map<Long, LocalTurnPlan> plans = new ConcurrentHashMap<>();
    final Map<Long, StartedTurn> started = new ConcurrentHashMap<>();
    volatile FakeLocalTurnClient client;
  }

  record StartedTurn(long executionId, String epoch, LocalTurnPlan plan) {}

  static final class FakeLocalTurnClient implements EnvironmentLocalTurnClient {
    final LocalTurnRouteIdentity route;
    final FakeEnvironmentLocalTurnClients owner;

    FakeLocalTurnClient(
        Long environment, UUID daemon, UUID generation, FakeEnvironmentLocalTurnClients owner) {
      route = new LocalTurnRouteIdentity(environment, daemon.toString(), generation);
      this.owner = owner;
    }

    @Override
    public LocalTurnRouteIdentity routeIdentity() {
      return route;
    }

    @Override
    public CompletableFuture<LocalTurnResult> exchange(LocalTurnControl control, Duration timeout) {
      if (control.hasProbe()) {
        assertEquals(1, control.getProbe().getRuntimesCount());
        owner.probeCount.incrementAndGet();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
          owner.probedInsideTransaction.set(true);
        }
        var capability =
            LocalRuntimeCapability.newBuilder()
                .setRuntime(control.getProbe().getRuntimes(0))
                .setInstalled(true)
                .setSupported(true)
                .setVersion(RUNTIME_VERSION)
                .setAnswer(true)
                .setCompact(true)
                .setNativeAgent(true)
                .setSteer("steer")
                .build();
        return CompletableFuture.completedFuture(
            reply(control).addCapabilities(capability).build());
      }
      if (control.hasAttach()) {
        long executionId = control.getAttach().getAuthorization().getExecutionId();
        StartedTurn turn = owner.started.get(control.getRunId());
        var result = reply(control).setExecutionId(executionId);
        if (turn == null) {
          result
              .setState(LocalTurnState.LOCAL_TURN_NOT_STARTED)
              .setHistory(LocalTurnHistory.LOCAL_HISTORY_UNAVAILABLE);
        } else {
          assertEquals(turn.executionId(), executionId);
          result
              .setState(LocalTurnState.LOCAL_TURN_RUNNING)
              .setHistory(LocalTurnHistory.LOCAL_HISTORY_COMPLETE)
              .setStreamEpoch(turn.epoch())
              .setLastCursor(5);
        }
        return CompletableFuture.completedFuture(result.build());
      }
      if (control.hasStart()) {
        LocalLaunchAuthorization authorization = control.getStart().getAuthorization();
        LocalTurnPlan plan = control.getStart().getPlan();
        assertEquals(route.daemonInstanceId(), authorization.getDaemonInstanceId());
        assertEquals(route.routeGeneration().toString(), authorization.getRouteGeneration());
        owner.plans.put(control.getRunId(), plan);
        String epoch = "fixture-epoch-" + control.getRunId();
        owner.started.put(
            control.getRunId(), new StartedTurn(authorization.getExecutionId(), epoch, plan));
        return CompletableFuture.completedFuture(
            reply(control)
                .setExecutionId(authorization.getExecutionId())
                .setState(LocalTurnState.LOCAL_TURN_ACCEPTED)
                .build());
      }
      return CompletableFuture.failedFuture(
          new AssertionError("Unexpected Local turn control action: " + control.getActionCase()));
    }

    static LocalTurnResult.Builder reply(LocalTurnControl control) {
      var result = LocalTurnResult.newBuilder().setRequestId(control.getRequestId());
      if (control.hasRunId()) {
        result.setRunId(control.getRunId());
      }
      return result;
    }

    @Override
    public AgentTurnSubscription subscribe(AgentTurnOpen open) throws IOException {
      StartedTurn turn = owner.started.get(open.getRunId());
      if (turn == null
          || turn.executionId() != open.getExecutionId()
          || !turn.epoch().equals(open.getStreamEpoch())
          || open.getCommittedCursor() < 0
          || open.getCommittedCursor() > 5) {
        throw new IOException("AgentTurn opened an unknown fixture execution, epoch, or cursor");
      }
      List<AgentTurnEvent> events =
          List.of(
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(1)
                  .setRuntimeEventJson(
                      "{\"type\":\"session\",\"streamEpoch\":\""
                          + turn.epoch()
                          + "\",\"seq\":1,\"nativeSessionId\":\""
                          + NATIVE_SESSION_ID
                          + "\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":true,\"stopJob\":true}}")
                  .build(),
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(2)
                  .setRuntimeEventJson(
                      "{\"type\":\"text\",\"streamEpoch\":\""
                          + turn.epoch()
                          + "\",\"seq\":2,\"step\":1,\"text\":\"local fixture assistant reply\"}")
                  .build(),
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(3)
                  .setRuntimeEventJson(
                      "{\"type\":\"step\",\"streamEpoch\":\""
                          + turn.epoch()
                          + "\",\"seq\":3,\"step\":1,\"continues\":false}")
                  .build(),
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(4)
                  .setTerminal(
                      LocalTurnTerminal.newBuilder()
                          .setEventJson(
                              "{\"type\":\"ended\",\"streamEpoch\":\""
                                  + turn.epoch()
                                  + "\",\"seq\":4,\"outcome\":{\"kind\":\"completed\"}}"))
                  .build(),
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(5)
                  .setExit(LocalTurnExit.newBuilder().setConfirmed(true))
                  .build());
      return new AgentTurnSubscription() {
        int index = Math.toIntExact(open.getCommittedCursor());

        @Override
        public AgentTurnEvent readEvent() throws IOException {
          if (index == events.size()) {
            throw new EOFException("Fixture Local turn stream ended");
          }
          return events.get(index++);
        }

        @Override
        public void acknowledge(long cursor) {}

        @Override
        public void finish() {}

        @Override
        public void close() {}
      };
    }
  }

  final class TestDispatcher implements AutoCloseable {
    final UUID node = nodeInstanceId;
    final HarnessWorkDispatcher dispatcher;
    final ExecutorService drain = Executors.newSingleThreadExecutor(threads("local-prep-drain-"));
    final ExecutorService workers = Executors.newFixedThreadPool(2, threads("local-prep-worker-"));
    final ScheduledExecutorService poll =
        Executors.newSingleThreadScheduledExecutor(threads("local-prep-poll-"));

    TestDispatcher(boolean includeDriverWorkers) {
      var config =
          new HarnessWorkDispatcherConfig(
              Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMillis(20), 16);
      Map<WorkTargetType, Consumer<ClaimedWork>> handlers = new HashMap<>();
      if (includeDriverWorkers) {
        handlers.putAll(driverRegistry.workHandlers());
      }
      handlers.put(WorkTargetType.THREAD, threadProcessor::process);
      handlers.put(WorkTargetType.TOOL, toolProcessor::process);
      handlers.put(BuiltinWorkType.MODEL, modelProcessor::process);
      dispatcher = new HarnessWorkDispatcher(node, store, config, drain, workers, poll, handlers);
    }

    void start() {
      dispatcher.start();
    }

    @Override
    public void close() {
      dispatcher.stop();
      drain.shutdownNow();
      workers.shutdownNow();
      poll.shutdownNow();
    }
  }

  static ThreadFactory threads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }
}
