package fun.fengwk.kkstudio.web.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceSchedules;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.work.WorkClaim;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Cross-node host preparation with a real READY Go Daemon and shared PostgreSQL. */
@Import(EnvironmentHostPreparationCrossNodeIntegrationTest.GatewayConfiguration.class)
class EnvironmentHostPreparationCrossNodeIntegrationTest extends WebPostgresTestSupport {

  private static final String SECRET = "host-preparation-cross-node-test-secret";
  private static final String PASSWORD = "host-preparation-test-password";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  // PostgresNotificationBus keeps its control and realtime LISTEN connections checked out.
  private static final int LISTEN_CONNECTIONS = 2;
  private static final Path TLS_DIR;
  private static final Path KEY_STORE;
  private static final Path TRUST_STORE;
  private static final HttpsServer OWNER_TLS;
  private static final URI OWNER_INTERNAL_ORIGIN;

  static {
    try {
      TLS_DIR = Files.createTempDirectory("host-preparation-tls-");
      KEY_STORE = TLS_DIR.resolve("node.p12");
      TRUST_STORE = TLS_DIR.resolve("trust.p12");
      generateTlsStores();
      OWNER_TLS = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      OWNER_TLS.setHttpsConfigurator(new HttpsConfigurator(serverSslContext()));
      OWNER_TLS.createContext("/", new OwnerForwarder());
      OWNER_TLS.start();
      OWNER_INTERNAL_ORIGIN = URI.create("https://localhost:" + OWNER_TLS.getAddress().getPort());
    } catch (Exception failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  @DynamicPropertySource
  static void clusterProperties(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.cluster.secret", () -> SECRET);
    registry.add("kk-studio.cluster.internal-url", OWNER_INTERNAL_ORIGIN::toString);
    registry.add("kk-studio.cluster.ssl-bundle", () -> "host-preparation-test");
    registry.add(
        "spring.ssl.bundle.jks.host-preparation-test.truststore.location",
        () -> "file:" + TRUST_STORE);
    registry.add("spring.ssl.bundle.jks.host-preparation-test.truststore.password", () -> PASSWORD);
    registry.add("spring.ssl.bundle.jks.host-preparation-test.truststore.type", () -> "PKCS12");
  }

  @LocalServerPort private int ownerPort;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private EnvironmentDaemonServer daemonServer;
  @Autowired private JdbcClusterNodeRegistry clusterNodes;
  @Autowired private ClusterInternalAuthentication authentication;
  @Autowired private HarnessWorkDispatcher ownerWorkers;
  @Autowired private HikariDataSource ownerPool;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID ownerNodeInstanceId;

  private ConfigurableApplicationContext secondContext;
  private Process daemon;
  private HttpClient secondClient;
  @TempDir private Path fixture;
  private Path daemonLog;
  private boolean workersStarted;
  private boolean ownerWorkersStarted;

  @Test
  void preparesSessionsAndTurnsThroughNonOwnerNode() throws Exception {
    startSecondNode();
    URI ownerOrigin = URI.create("http://127.0.0.1:" + ownerPort);
    OWNER_HTTP_PORT.set(ownerPort);
    URI secondOrigin = secondOrigin();
    clusterNodes.registerLocalNode(OWNER_INTERNAL_ORIGIN, Duration.ofMinutes(30));
    UUID ownerNode = ownerNodeInstanceId;
    UUID secondNode = secondNodeId();
    assertNotEquals(ownerNode, secondNode);

    Path cwd = Files.createDirectory(fixture.resolve("work"));
    Path globalRules =
        Files.createDirectories(fixture.resolve("home/.agents")).resolve("AGENTS.md");
    Files.writeString(globalRules, "cross-node-host-rule-marker\n");

    JsonNode env =
        send(
            ownerClient(),
            request(ownerOrigin, "/api/platform/environments")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"name\":\"host-routing\",\"daemonConfig\":{}}")),
            201);
    String envId = env.required("id").asString();
    DaemonBinary.BoundCard card =
        DaemonBinary.bind(
            ownerClient(),
            ownerOrigin,
            adminCookieHeader(),
            envId,
            env.required("version").asString());
    Path cardRoot = fixture.resolve("cards");
    DaemonBinary.provisionCard(cardRoot, card);
    Path distribution = fixture.resolve("distribution");
    installLocalBridge(distribution);
    Path binary = DaemonBinary.build(repositoryRoot(), distribution.resolve("kk-cli"));
    daemonLog = fixture.resolve("daemon.log");
    ProcessBuilder daemonBuilder =
        new ProcessBuilder(
            binary.toString(),
            "daemon",
            "start",
            envId,
            "--card-root",
            cardRoot.toAbsolutePath().toString(),
            "--runtime-dir",
            distribution.toAbsolutePath().toString());
    daemonBuilder.directory(fixture.toFile());
    daemonBuilder.redirectErrorStream(true).redirectOutput(daemonLog.toFile());
    daemonBuilder.environment().put("HOME", fixture.resolve("home").toString());
    daemonBuilder.environment().put("USERPROFILE", fixture.resolve("home").toString());
    daemonBuilder.environment().remove("GODEBUG");
    daemon = daemonBuilder.start();
    awaitReady(envId);
    assertTrue(daemonServer.connectionIdentity(EnvironmentId.parse(envId)).isPresent());
    assertTrue(
        secondContext
            .getBean(EnvironmentDaemonServer.class)
            .connectionIdentity(EnvironmentId.parse(envId))
            .isEmpty(),
        "the second node must not have a local Daemon session");
    assertInternalRouteGuards(ownerOrigin, secondOrigin, envId, daemonInstanceId(envId), cwd);

    JsonNode spaces = send(secondClient, request(secondOrigin, "/api/chat-spaces").GET(), 200);
    String spaceId = spaces.get(0).required("id").asString();
    // The directory picker runs on the same remote host as create, not in the Studio process.
    Path child = Files.createDirectory(cwd.resolve("project with spaces"));
    // A blank child cannot be a picker cursor; it must not invalidate the other choices.
    Files.createDirectory(cwd.resolve("\u2003"));
    Files.writeString(cwd.resolve("private.txt"), "not directory metadata");
    var listingRequest =
        request(
                secondOrigin,
                "/api/chat-spaces/" + spaceId + "/environments/" + envId + "/directories")
            .header("Content-Type", "application/json");
    var home =
        send(secondClient, listingRequest.POST(HttpRequest.BodyPublishers.ofString("{}")), 200);
    assertEquals(
        fixture.resolve("home").toString().replace('\\', '/'), home.path("path").asString());
    assertTrue(home.path("directories").toString().contains(".agents"));
    var listing =
        send(
            secondClient,
            listingRequest.POST(
                HttpRequest.BodyPublishers.ofString(
                    JSON.createObjectNode().put("path", cwd.toString()).toString())),
            200);
    assertEquals(
        List.of(child.getFileName().toString()),
        JSON.convertValue(listing.required("directories"), List.class));
    send(
        secondClient,
        request(
                secondOrigin,
                "/api/chat-spaces/" + UUID.randomUUID() + "/environments/" + envId + "/directories")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")),
        404);
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = (select id from studio_user where username='kkstudio') and name='default-assistant'",
            UUID.class);
    JsonNode localAgent =
        send(
            secondClient,
            request(secondOrigin, "/api/platform/agents")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"name\":\"cross-node-local\",\"driver\":\"local\",\"runtime\":\"claude\",\"nativeAgent\":\"fixture-profile\",\"tools\":[],\"skills\":[],\"subagentIds\":[],\"launchArgs\":[]}")),
            201);
    UUID localAgentId = UUID.fromString(localAgent.required("id").asString());
    JsonNode unsupportedAgent =
        send(
            secondClient,
            request(secondOrigin, "/api/platform/agents")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"name\":\"cross-node-unsupported\",\"driver\":\"local\",\"runtime\":\"opencode\",\"tools\":[],\"skills\":[],\"subagentIds\":[],\"launchArgs\":[]}")),
            201);
    UUID unsupportedAgentId = UUID.fromString(unsupportedAgent.required("id").asString());

    String createBody =
        JSON.createObjectNode()
            .put("title", "B-created")
            .put("environmentId", envId)
            .put("cwd", cwd.toAbsolutePath().toString())
            .put("agentId", agentId.toString())
            .toString();
    JsonNode created =
        send(
            secondClient,
            request(secondOrigin, "/api/chat-spaces/" + spaceId + "/sessions")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(createBody)),
            200);
    UUID sessionId = UUID.fromString(created.required("sessionId").asString());
    UUID threadId = UUID.fromString(created.required("threadId").asString());
    assertEquals(
        ownerNode,
        jdbc.queryForObject(
            "select owner_node_id from environment_connection where environment_id=?",
            UUID.class,
            UUID.fromString(envId)));
    assertEquals(
        cwd.toAbsolutePath().toString(),
        jdbc.queryForObject(
            "select cwd from chat_space_item where harness_session_id=?", String.class, sessionId));

    String threadPath = "/api/harness/threads/" + threadId;
    JsonNode thread = send(secondClient, request(secondOrigin, threadPath).GET(), 200);
    String head = thread.required("thread").required("headEntryId").asString();
    String turnBody =
        JSON.createObjectNode()
            .put("expectedHeadEntryId", head)
            .put("agentId", agentId.toString())
            .set("contents", JSON.readTree("[{\"type\":\"TEXT\",\"text\":\"host routing test\"}]"))
            .toString();
    workersStart();
    JsonNode started =
        send(
            secondClient,
            request(secondOrigin, threadPath + "/turns")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(turnBody)),
            200);
    awaitTurnEnd(sessionId);
    String frozen =
        jdbc.queryForObject(
            "select payload #>> '{identity,agent,effectiveParameters}' from harness_entry where session_id=? and entry_type='TURN_START' order by entry_seq desc limit 1",
            String.class,
            sessionId);
    JsonNode effective = JSON.readTree(frozen);
    assertTrue(
        effective
            .path("builtinPromptHost")
            .path("hostContext")
            .path("rules")
            .toString()
            .contains("cross-node-host-rule-marker"),
        effective.toString());
    assertNotNull(started.required("turnId"));

    // The owner node produces the same host rule evidence when it handles its own request.
    JsonNode ownerCreated =
        send(
            ownerClient(),
            request(ownerOrigin, "/api/chat-spaces/" + spaceId + "/sessions")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(createBody)),
            200);
    UUID ownerSession = UUID.fromString(ownerCreated.required("sessionId").asString());
    UUID ownerThread = UUID.fromString(ownerCreated.required("threadId").asString());
    JsonNode ownerThreadSnapshot =
        send(ownerClient(), request(ownerOrigin, "/api/harness/threads/" + ownerThread).GET(), 200);
    String ownerHead = ownerThreadSnapshot.required("thread").required("headEntryId").asString();
    JsonNode ownerTurn =
        send(
            ownerClient(),
            request(ownerOrigin, "/api/harness/threads/" + ownerThread + "/turns")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(turnBody(ownerHead, agentId))),
            200);
    awaitTurnEnd(ownerSession);
    JsonNode ownerFrozen = frozenAgentParameters(ownerSession);
    assertEquals(
        effective.path("builtinPromptHost").path("hostContext").path("rules"),
        ownerFrozen.path("builtinPromptHost").path("hostContext").path("rules"));
    assertNotNull(ownerTurn.required("turnId"));

    // Fork probes the same owner directly from the other Studio node.
    String turnEndId =
        jdbc.queryForObject(
            "select id::text from harness_entry where session_id=? and entry_type='TURN_END' order by entry_seq desc limit 1",
            String.class,
            sessionId);
    String forkBody =
        JSON.createObjectNode()
            .put("sourceSessionId", sessionId.toString())
            .put("sourceThreadId", threadId.toString())
            .put("turnEndEntryId", turnEndId)
            .put("title", "B-fork")
            .put("environmentId", envId)
            .put("cwd", cwd.toAbsolutePath().toString())
            .toString();
    JsonNode fork =
        send(
            secondClient,
            request(secondOrigin, "/api/chat-spaces/" + spaceId + "/forks")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(forkBody)),
            200);
    assertEquals(
        cwd.toString(),
        jdbc.queryForObject(
            "select cwd from chat_space_item where harness_session_id=?",
            String.class,
            UUID.fromString(fork.required("sessionId").asString())));
    assertEquals(
        "READY",
        jdbc.queryForObject(
            "select status from environment_connection where environment_id=?",
            String.class,
            UUID.fromString(envId)));

    // Let the production schedule mailbox become due, then claim and dispatch it on B.
    JsonNode schedule =
        send(
            secondClient,
            request(secondOrigin, "/api/chat-spaces/" + spaceId + "/schedules")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        """
            {"title":"Cross-node schedule","message":"scheduled host routing","enabled":true,
             "trigger":{"type":"REPEAT","frequency":"CRON","cron":"* * * * *"},
             "timeZone":"UTC","agentId":"%s",
             "target":{"type":"NEW_SESSION","environmentId":"%s","cwd":"%s"}}
            """
                            .formatted(agentId, envId, cwd.toAbsolutePath()))),
            200);
    UUID scheduleId = UUID.fromString(schedule.required("id").asString());
    ChatSpaceSchedules schedules = secondContext.getBean(ChatSpaceSchedules.class);
    WorkClaim claim = awaitScheduleClaim(schedules);
    schedules.dispatch(claim);
    JsonNode runs =
        send(
            secondClient,
            request(
                    secondOrigin,
                    "/api/chat-spaces/" + spaceId + "/schedules/" + scheduleId + "/runs")
                .GET(),
            200);
    JsonNode run = runs.required("items").get(0);
    assertEquals("SUBMITTED", run.required("result").asString(), runs.toString());
    UUID scheduledThread = UUID.fromString(run.required("outputThreadId").asString());
    UUID scheduledSession =
        jdbc.queryForObject(
            "select session_id from harness_thread where id=?", UUID.class, scheduledThread);
    awaitTurnEnd(scheduledSession);
    JsonNode scheduledFrozen = frozenAgentParameters(scheduledSession);
    assertEquals(
        effective.path("builtinPromptHost").path("hostContext").path("rules"),
        scheduledFrozen.path("builtinPromptHost").path("hostContext").path("rules"));

    // Local execution work is environment-affine; keep its dispatcher on owner A only.
    if (workersStarted) {
      secondContext.getBean(HarnessWorkDispatcher.class).stop();
      workersStarted = false;
    }
    // A Local turn starts and compacts on A while its authenticated requests arrive at B.
    ownerWorkers.start();
    ownerWorkersStarted = true;
    String localTurn =
        startLocalTurnWithHeldProbe(
            secondClient,
            secondOrigin,
            threadPath,
            localAgentId,
            distribution.resolve("runtime/localagent"));
    awaitLocalCompletion(localTurn);
    JsonNode localEvidence = localTurnParameters(localTurn);
    assertEquals("1.2.3", localEvidence.required("localRuntimeVersion").asString());
    assertTrue(localEvidence.path("localRuntimeCapabilities").path("compact").asBoolean());
    String nativeSession = localFact(localTurn, "native_session_id");
    assertEquals("host-routing-native-session", nativeSession);

    String compactTurn = compactLocalTurn(secondClient, secondOrigin, threadPath);
    awaitLocalCompletion(compactTurn);
    assertEquals(nativeSession, localFact(compactTurn, "native_session_id"));
    assertEquals(List.of("NATIVE_COMPACTION"), nativeTurnEntries(compactTurn));
    JsonNode compactEvidence = localTurnParameters(compactTurn);
    assertEquals("1.2.3", compactEvidence.required("localRuntimeVersion").asString());
    assertTrue(compactEvidence.path("localRuntimeCapabilities").path("compact").asBoolean());

    String ownerThreadPath = "/api/harness/threads/" + ownerThread;
    String ownerLocal = startLocalTurn(ownerClient(), ownerOrigin, ownerThreadPath, localAgentId);
    awaitLocalCompletion(ownerLocal);
    assertSameRuntimeEvidence(localEvidence, localTurnParameters(ownerLocal));
    String ownerCompact = compactLocalTurn(ownerClient(), ownerOrigin, ownerThreadPath);
    awaitLocalCompletion(ownerCompact);
    assertSameRuntimeEvidence(compactEvidence, localTurnParameters(ownerCompact));

    int turnsBeforeUnsupported =
        jdbc.queryForObject(
            "select count(*) from harness_entry where entry_type='TURN_START'", Integer.class);
    JsonNode unsupportedThread = send(secondClient, request(secondOrigin, threadPath).GET(), 200);
    String unsupportedHead =
        unsupportedThread.required("thread").required("headEntryId").asString();
    var unsupportedResponse =
        secondClient.send(
            request(secondOrigin, threadPath + "/turns")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        turnBody(unsupportedHead, unsupportedAgentId)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(409, unsupportedResponse.statusCode(), unsupportedResponse.body());
    assertEquals(
        "LOCAL_RUNTIME_UNSUPPORTED",
        JSON.readTree(unsupportedResponse.body()).required("reason").asString());
    assertEquals(
        turnsBeforeUnsupported,
        jdbc.queryForObject(
            "select count(*) from harness_entry where entry_type='TURN_START'", Integer.class));

    // A real owner transport outage is surfaced as retryable and commits no product records.
    int sessionsBeforeFailure =
        jdbc.queryForObject("select count(*) from harness_session", Integer.class);
    int turnsBeforeFailure =
        jdbc.queryForObject(
            "select count(*) from harness_entry where entry_type='TURN_START'", Integer.class);
    OWNER_FAIL_NEXT.set(true);
    var unavailableResponse =
        secondClient.send(
            request(secondOrigin, "/api/chat-spaces/" + spaceId + "/sessions")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(createBody))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(409, unavailableResponse.statusCode(), unavailableResponse.body());
    assertEquals(
        "HOST_PREPARATION_UNAVAILABLE",
        JSON.readTree(unavailableResponse.body()).required("reason").asString());
    assertTrue(!OWNER_FAIL_NEXT.get(), "the one-shot TLS owner outage must be consumed");
    assertEquals(
        sessionsBeforeFailure,
        jdbc.queryForObject("select count(*) from harness_session", Integer.class));
    assertEquals(
        turnsBeforeFailure,
        jdbc.queryForObject(
            "select count(*) from harness_entry where entry_type='TURN_START'", Integer.class));
    assertOldDaemonEvidenceIsRejected(secondOrigin, spaceId, createBody, envId, daemonBuilder);
  }

  private void assertOldDaemonEvidenceIsRejected(
      URI secondOrigin,
      String spaceId,
      String createBody,
      String environment,
      ProcessBuilder daemonBuilder)
      throws Exception {
    UUID oldDaemon = daemonInstanceId(environment);
    int before = jdbc.queryForObject("select count(*) from harness_session", Integer.class);
    var held = new HeldOwnerResponse(new CountDownLatch(1), new CountDownLatch(1));
    OWNER_HOLD_NEXT.set(held);
    var pending =
        secondClient.sendAsync(
            request(secondOrigin, "/api/chat-spaces/" + spaceId + "/sessions")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(createBody))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    try {
      assertTrue(
          held.resolved().await(5, TimeUnit.SECONDS), "owner did not return the successful probe");
      // Same cwd and owner, but a different real Daemon process before consuming the old result.
      daemon.destroy();
      assertTrue(daemon.waitFor(3, TimeUnit.SECONDS), "old Daemon must exit");
      daemon = daemonBuilder.start();
      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      UUID current = null;
      while (System.nanoTime() < deadline) {
        assertTrue(daemon.isAlive(), () -> "replacement Daemon exited: " + readLog());
        current = daemonInstanceId(environment);
        if (current != null && !current.equals(oldDaemon)) {
          break;
        }
        Thread.sleep(20);
      }
      assertNotNull(current, "replacement Daemon must reach READY");
      assertNotEquals(oldDaemon, current, "replacement Daemon must have a new instance ID");
    } finally {
      held.release().countDown();
      OWNER_HOLD_NEXT.compareAndSet(held, null);
    }
    var rejected = pending.get(5, TimeUnit.SECONDS);
    assertEquals(409, rejected.statusCode(), rejected.body());
    assertEquals(
        "HOST_PREPARATION_STALE", JSON.readTree(rejected.body()).required("reason").asString());
    assertEquals(
        before, jdbc.queryForObject("select count(*) from harness_session", Integer.class));
  }

  @AfterAll
  static void stopOwnerTls() {
    OWNER_TLS.stop(0);
    try {
      Files.deleteIfExists(KEY_STORE);
      Files.deleteIfExists(TRUST_STORE);
      Files.deleteIfExists(TLS_DIR);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot clean host preparation TLS fixture", failure);
    }
  }

  @AfterEach
  void closeFixtures() throws Exception {
    if (ownerWorkersStarted) {
      ownerWorkers.stop();
      ownerWorkersStarted = false;
    }
    if (daemon != null) {
      daemon.destroy();
      if (!daemon.waitFor(15, TimeUnit.SECONDS)) {
        daemon.destroyForcibly();
        daemon.waitFor(5, TimeUnit.SECONDS);
      }
    }
    if (secondContext != null) {
      if (workersStarted) {
        secondContext.getBean(HarnessWorkDispatcher.class).stop();
        workersStarted = false;
      }
      UUID node = secondNodeId();
      secondContext.close();
      jdbc.update("delete from cluster_node where instance_id=?", node);
    }
  }

  private void startSecondNode() throws Exception {
    secondContext =
        new SpringApplication(WebTestApplication.class, GatewayConfiguration.class)
            .run(
                "--spring.datasource.driver-class-name=" + Driver.class.getName(),
                "--spring.datasource.url=" + sharedJdbcUrl(),
                "--spring.datasource.username=" + sharedJdbcUsername(),
                "--spring.datasource.password=" + sharedJdbcPassword(),
                "--spring.flyway.enabled=false",
                "--kk-studio.harness.runtime.workers-enabled=false",
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--server.ssl.bundle=host-preparation-node",
                "--spring.ssl.bundle.jks.host-preparation-node.keystore.location=file:" + KEY_STORE,
                "--spring.ssl.bundle.jks.host-preparation-node.keystore.password=" + PASSWORD,
                "--spring.ssl.bundle.jks.host-preparation-node.keystore.type=PKCS12",
                "--spring.ssl.bundle.jks.host-preparation-test.truststore.location=file:"
                    + TRUST_STORE,
                "--spring.ssl.bundle.jks.host-preparation-test.truststore.password=" + PASSWORD,
                "--spring.ssl.bundle.jks.host-preparation-test.truststore.type=PKCS12",
                "--kk-studio.cluster.secret=" + SECRET,
                "--kk-studio.cluster.internal-url=" + OWNER_INTERNAL_ORIGIN,
                "--kk-studio.cluster.ssl-bundle=host-preparation-test",
                "--kk-studio.cluster.node-lease=30m",
                "--kk-studio.cluster.heartbeat-interval=10m");
    secondContext
        .getBean(JdbcClusterNodeRegistry.class)
        .registerLocalNode(secondOrigin(), Duration.ofMinutes(30));
    secondClient =
        HttpClient.newBuilder()
            .sslContext(trustSslContext())
            .connectTimeout(Duration.ofSeconds(5))
            .build();
  }

  private UUID secondNodeId() {
    return secondContext.getBean("nodeInstanceId", UUID.class);
  }

  private URI secondOrigin() {
    var context = (ServletWebServerApplicationContext) secondContext;
    return URI.create("https://localhost:" + context.getWebServer().getPort());
  }

  private HttpClient ownerClient() {
    return HttpClient.newHttpClient();
  }

  private HttpRequest.Builder request(URI origin, String path) {
    return HttpRequest.newBuilder(origin.resolve(path))
        .timeout(Duration.ofSeconds(30))
        .header("Origin", origin.toString())
        .header("Cookie", adminCookieHeader());
  }

  private JsonNode send(HttpClient client, HttpRequest.Builder builder, int status)
      throws Exception {
    var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private void awaitReady(String environment) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (System.nanoTime() < deadline) {
      assertTrue(daemon.isAlive(), () -> "Daemon exited: " + readLog());
      if (Boolean.TRUE.equals(
          jdbc.queryForObject(
              "select exists(select 1 from environment_connection where environment_id=? and status='READY' and lease_until > statement_timestamp())",
              Boolean.class,
              UUID.fromString(environment)))) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("Daemon did not reach READY: " + readLog());
  }

  private UUID daemonInstanceId(String environment) {
    return jdbc
        .queryForList(
            """
        select daemon_instance_id from environment_connection
        where environment_id = ? and status = 'READY' and lease_until > statement_timestamp()
        """,
            UUID.class,
            UUID.fromString(environment))
        .stream()
        .findFirst()
        .orElse(null);
  }

  private JsonNode frozenAgentParameters(UUID session) throws Exception {
    return JSON.readTree(
        jdbc.queryForObject(
            "select payload #>> '{identity,agent,effectiveParameters}' from harness_entry where session_id=? and entry_type='TURN_START' order by entry_seq desc limit 1",
            String.class,
            session));
  }

  private JsonNode localTurnParameters(String turn) throws Exception {
    return JSON.readTree(
        jdbc.queryForObject(
            "select e.payload #>> '{identity,agent,effectiveParameters}' from local_turn_execution l join harness_entry e on e.id=l.turn_start_entry_id where l.id=?",
            String.class,
            UUID.fromString(turn)));
  }

  private void awaitLocalCompletion(String turn) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    while (System.nanoTime() < deadline) {
      String terminal = localFact(turn, "terminal_status");
      String exit = localExitState(turn);
      if ("SUCCEEDED".equals(terminal) && "REMOTE_ACKNOWLEDGED".equals(exit)) {
        return;
      }
      Thread.sleep(100);
    }
    assertEquals("SUCCEEDED", localFact(turn, "terminal_status"));
    assertEquals("REMOTE_ACKNOWLEDGED", localExitState(turn));
  }

  private String localFact(String turn, String field) {
    return jdbc
        .query(
            "select to_jsonb(l) ->> ? from local_turn_execution l where id=?",
            (rs, row) -> {
              String value = rs.getString(1);
              return value == null ? "" : value;
            },
            field,
            UUID.fromString(turn))
        .stream()
        .findFirst()
        .orElse("");
  }

  private String localExitState(String turn) {
    return jdbc
        .query(
            "select state from harness_execution_exit where execution_id=?",
            (rs, row) -> rs.getString(1),
            UUID.fromString(turn))
        .stream()
        .findFirst()
        .orElse("");
  }

  private List<String> nativeTurnEntries(String turn) {
    return jdbc.queryForList(
        """
        select e.entry_type from local_turn_execution l
          join harness_entry start_entry on start_entry.id=l.turn_start_entry_id
          join harness_entry end_entry on end_entry.id=l.turn_end_entry_id
          join harness_entry e on e.session_id=l.session_id
            and e.entry_seq > start_entry.entry_seq and e.entry_seq < end_entry.entry_seq
        where l.id=? order by e.entry_seq
        """,
        String.class,
        UUID.fromString(turn));
  }

  private void installLocalBridge(Path distribution) throws IOException {
    Path localAgent = distribution.resolve("runtime/localagent");
    Files.createDirectories(localAgent);
    copyResource(
        "/fun/fengwk/kkstudio/web/environment/host-routing-local-node.sh",
        localAgent.resolve("node"));
    copyResource(
        "/fun/fengwk/kkstudio/web/environment/host-routing-local-bridge.sh",
        localAgent.resolve("bridge.mjs"));
    if (Files.getFileStore(localAgent).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(
          localAgent.resolve("node"), PosixFilePermissions.fromString("rwx------"));
      Files.setPosixFilePermissions(
          localAgent.resolve("bridge.mjs"), PosixFilePermissions.fromString("rwx------"));
    }
  }

  private void copyResource(String resource, Path target) throws IOException {
    try (var input = getClass().getResourceAsStream(resource)) {
      if (input == null) {
        throw new IllegalStateException("Missing test resource " + resource);
      }
      Files.copy(input, target);
    }
  }

  private String startLocalTurn(HttpClient client, URI origin, String path, UUID agentId)
      throws Exception {
    return send(
            client,
            request(origin, path + "/turns")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        turnBody(head(client, origin, path), agentId))),
            200)
        .required("turnId")
        .asString();
  }

  /**
   * Starts a Local turn through B while A's runtime probe is held open on the Daemon. While the
   * request waits on host I/O, each node may keep only its LISTEN connections checked out: A's
   * Daemon control reader needs the rest of the pool for heartbeats queued ahead of the probe
   * reply, so a connection kept across the probe stalls the reply until the probe times out.
   */
  private String startLocalTurnWithHeldProbe(
      HttpClient client, URI origin, String path, UUID agentId, Path bridge) throws Exception {
    Path hold = Files.createFile(bridge.resolve("probe.hold"));
    try {
      var response =
          client.sendAsync(
              request(origin, path + "/turns")
                  .header("Idempotency-Key", UUID.randomUUID().toString())
                  .header("Content-Type", "application/json")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          turnBody(head(client, origin, path), agentId)))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      awaitHeldProbe(bridge.resolve("probe.waiting"));
      assertOnlyListenConnectionsCheckedOut(
          Map.of(
              "owner A", ownerPool, "non-owner B", secondContext.getBean(HikariDataSource.class)));
      Files.delete(hold);
      var started = response.get(30, TimeUnit.SECONDS);
      assertEquals(200, started.statusCode(), started.body());
      return JSON.readTree(started.body()).required("turnId").asString();
    } finally {
      Files.deleteIfExists(hold);
    }
  }

  private void awaitHeldProbe(Path waiting) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!Files.exists(waiting)) {
      assertTrue(daemon.isAlive(), () -> "Daemon exited: " + readLog());
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("The owner's runtime probe was not held: " + readLog());
      }
      Thread.sleep(20);
    }
  }

  /**
   * Background work borrows connections only briefly, so each pool settles to its LISTEN
   * connections within milliseconds. A request that keeps a connection across the held probe never
   * lets its pool settle.
   */
  private static void assertOnlyListenConnectionsCheckedOut(Map<String, HikariDataSource> pools)
      throws InterruptedException {
    Map<String, Integer> lowest = new HashMap<>();
    Set<String> unsettled = new HashSet<>(pools.keySet());
    long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
    while (!unsettled.isEmpty() && System.nanoTime() < deadline) {
      for (var node = unsettled.iterator(); node.hasNext(); ) {
        String name = node.next();
        int active = pools.get(name).getHikariPoolMXBean().getActiveConnections();
        lowest.merge(name, active, Math::min);
        if (active <= LISTEN_CONNECTIONS) {
          node.remove();
        }
      }
      Thread.sleep(5);
    }
    assertTrue(
        unsettled.isEmpty(),
        () ->
            "Pooled connections stayed checked out while the probe waited; lowest active "
                + lowest
                + ", LISTEN connections "
                + LISTEN_CONNECTIONS);
  }

  private String compactLocalTurn(HttpClient client, URI origin, String path) throws Exception {
    String body =
        JSON.createObjectNode().put("expectedHeadEntryId", head(client, origin, path)).toString();
    return send(
            client,
            request(origin, path + "/compact")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)),
            202)
        .required("turnId")
        .asString();
  }

  private String head(HttpClient client, URI origin, String path) throws Exception {
    return send(client, request(origin, path).GET(), 200)
        .required("thread")
        .required("headEntryId")
        .asString();
  }

  private static void assertSameRuntimeEvidence(JsonNode first, JsonNode second) {
    assertEquals(first.required("localRuntimeVersion"), second.required("localRuntimeVersion"));
    assertEquals(
        first.required("localRuntimeCapabilities"), second.required("localRuntimeCapabilities"));
  }

  private String turnBody(String head, UUID agentId) {
    var content = JSON.createObjectNode().put("type", "TEXT").put("text", "host routing test");
    return JSON.createObjectNode()
        .put("expectedHeadEntryId", head)
        .put("agentId", agentId.toString())
        .set("contents", JSON.createArrayNode().add(content))
        .toString();
  }

  private void assertInternalRouteGuards(
      URI ownerOrigin, URI secondOrigin, String environment, UUID currentDaemon, Path cwd)
      throws Exception {
    String path =
        EnvironmentHostPreparationPaths.path(UUID.fromString(environment), currentDaemon, "cwd");
    String body =
        JSON.createObjectNode().put("cwd", cwd.toString()).put("use", "SESSION_CREATE").toString();
    var unsigned =
        HttpRequest.newBuilder(ownerOrigin.resolve(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    var rejected = ownerClient().send(unsigned, HttpResponse.BodyHandlers.ofString());
    assertEquals(401, rejected.statusCode(), rejected.body());

    var wrongOwnerRequest =
        HttpRequest.newBuilder(secondOrigin.resolve(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    authentication.sign("POST", path, secondNodeId()).forEach(wrongOwnerRequest::header);
    var wrongOwner =
        secondClient.send(wrongOwnerRequest.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(409, wrongOwner.statusCode(), wrongOwner.body());
    assertEquals(
        "HOST_PREPARATION_STALE", JSON.readTree(wrongOwner.body()).required("reason").asString());

    UUID staleDaemon = UUID.randomUUID();
    String stalePath =
        EnvironmentHostPreparationPaths.path(UUID.fromString(environment), staleDaemon, "cwd");
    Map<String, String> headers = authentication.sign("POST", stalePath, ownerNodeInstanceId);
    HttpRequest.Builder staleRequest =
        HttpRequest.newBuilder(ownerOrigin.resolve(stalePath))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    headers.forEach(staleRequest::header);
    var stale = ownerClient().send(staleRequest.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(409, stale.statusCode(), stale.body());
    assertEquals(
        "HOST_PREPARATION_STALE", JSON.readTree(stale.body()).required("reason").asString());
  }

  private void workersStart() {
    // Workers are started only after the two-node fixture and real READY route are established.
    secondContext.getBean(HarnessWorkDispatcher.class).start();
    workersStarted = true;
  }

  private WorkClaim awaitScheduleClaim(ChatSpaceSchedules schedules) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
    while (System.nanoTime() < deadline) {
      var claim = schedules.claim();
      if (claim.isPresent()) {
        return claim.get();
      }
      Thread.sleep(250);
    }
    throw new AssertionError("Scheduled occurrence did not become claimable");
  }

  private void awaitTurnEnd(UUID session) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    while (System.nanoTime() < deadline) {
      Integer count =
          jdbc.queryForObject(
              "select count(*) from harness_entry where session_id=? and entry_type='TURN_END'",
              Integer.class,
              session);
      if (count != null && count > 0) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("Builtin turn did not end");
  }

  private String readLog() {
    try {
      return daemonLog == null ? "" : Files.readString(daemonLog);
    } catch (IOException failure) {
      return "daemon log unavailable";
    }
  }

  private static Path repositoryRoot() {
    for (Path current = Path.of("").toAbsolutePath();
        current != null;
        current = current.getParent()) {
      if (Files.isRegularFile(current.resolve("daemon/go.mod"))) {
        return current;
      }
    }
    throw new IllegalStateException("Repository root not found");
  }

  private static SSLContext serverSslContext() throws Exception {
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(KEY_STORE)) {
      keys.load(input, PASSWORD.toCharArray());
    }
    KeyManagerFactory managers =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    managers.init(keys, PASSWORD.toCharArray());
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(managers.getKeyManagers(), null, null);
    return context;
  }

  private static SSLContext trustSslContext() throws Exception {
    KeyStore trust = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(TRUST_STORE)) {
      trust.load(input, PASSWORD.toCharArray());
    }
    TrustManagerFactory managers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    managers.init(trust);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, managers.getTrustManagers(), null);
    return context;
  }

  private static void generateTlsStores() throws Exception {
    keytool(
        "-genkeypair",
        "-alias",
        "node",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-dname",
        "CN=localhost",
        "-ext",
        "SAN=dns:localhost",
        "-validity",
        "2",
        "-storetype",
        "PKCS12",
        "-keystore",
        KEY_STORE.toString(),
        "-storepass",
        PASSWORD,
        "-keypass",
        PASSWORD);
    Path certificate = TLS_DIR.resolve("node.cer");
    keytool(
        "-exportcert",
        "-alias",
        "node",
        "-keystore",
        KEY_STORE.toString(),
        "-storetype",
        "PKCS12",
        "-storepass",
        PASSWORD,
        "-file",
        certificate.toString());
    keytool(
        "-importcert",
        "-noprompt",
        "-alias",
        "node",
        "-file",
        certificate.toString(),
        "-storetype",
        "PKCS12",
        "-keystore",
        TRUST_STORE.toString(),
        "-storepass",
        PASSWORD);
    Files.deleteIfExists(certificate);
    if (Files.getFileStore(TLS_DIR).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(TLS_DIR, PosixFilePermissions.fromString("rwx------"));
      Files.setPosixFilePermissions(KEY_STORE, PosixFilePermissions.fromString("rw-------"));
      Files.setPosixFilePermissions(TRUST_STORE, PosixFilePermissions.fromString("rw-------"));
    }
  }

  private static void keytool(String... args) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS), "keytool timed out");
    assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
  }

  private static final class OwnerForwarder implements HttpHandler {
    private final HttpClient client = HttpClient.newHttpClient();

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      try {
        if (OWNER_FAIL_NEXT.compareAndSet(true, false)) {
          exchange.sendResponseHeaders(503, -1);
          return;
        }
        URI target =
            URI.create("http://127.0.0.1:" + OWNER_HTTP_PORT.get() + exchange.getRequestURI());
        HttpRequest.Builder request = HttpRequest.newBuilder(target);
        exchange
            .getRequestHeaders()
            .forEach(
                (name, values) -> {
                  if (!name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("content-length")) {
                    values.forEach(value -> request.header(name, value));
                  }
                });
        byte[] body = exchange.getRequestBody().readAllBytes();
        String method = exchange.getRequestMethod();
        request.method(
            method,
            body.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<byte[]> response =
            client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        var held = OWNER_HOLD_NEXT.getAndSet(null);
        if (held != null && response.statusCode() == 200) {
          held.resolved().countDown();
          if (!held.release().await(10, TimeUnit.SECONDS)) {
            throw new IOException("timed out holding a successful owner response");
          }
        }
        Headers headers = exchange.getResponseHeaders();
        response
            .headers()
            .map()
            .forEach(
                (name, values) -> {
                  if (!name.equalsIgnoreCase("content-length")
                      && !name.equalsIgnoreCase("connection")) {
                    headers.put(name, values);
                  }
                });
        byte[] responseBody = response.body();
        exchange.sendResponseHeaders(
            response.statusCode(), responseBody.length == 0 ? -1 : responseBody.length);
        if (responseBody.length > 0) {
          exchange.getResponseBody().write(responseBody);
        }
      } catch (InterruptedException failure) {
        Thread.currentThread().interrupt();
        throw new IOException(failure);
      } finally {
        exchange.close();
      }
    }
  }

  private static final AtomicBoolean OWNER_FAIL_NEXT = new AtomicBoolean();
  private static final AtomicReference<HeldOwnerResponse> OWNER_HOLD_NEXT = new AtomicReference<>();

  private record HeldOwnerResponse(CountDownLatch resolved, CountDownLatch release) {}

  private static final AtomicReference<Integer> OWNER_HTTP_PORT = new AtomicReference<>();

  @Configuration(proxyBeanMethods = false)
  static class GatewayConfiguration {
    @Bean
    @Primary
    SingleModelGateway hostRoutingModel() {
      return SingleModelGateway.of(
          execution ->
              new ModelGateway.Admitted() {
                @Override
                public ModelGateway.Outcome run(ModelGateway.Sink sink) {
                  return new ModelGateway.Succeeded(
                      new ProviderCompletion(
                          new ProviderResponse(
                              "cross-node builtin response",
                              null,
                              List.of(),
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L),
                              null,
                              null,
                              "{}")));
                }

                @Override
                public void close() {}
              });
    }
  }
}
