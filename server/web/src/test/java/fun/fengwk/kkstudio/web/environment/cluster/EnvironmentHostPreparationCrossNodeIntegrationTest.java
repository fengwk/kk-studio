package fun.fengwk.kkstudio.web.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.jetty.JettyServerCustomizer;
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
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.work.WorkClaim;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.net.ServerSocket;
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
import java.util.concurrent.TimeUnit;

/** Cross-node host preparation with a real READY Go Daemon and shared PostgreSQL. */
@Import({
  EnvironmentHostPreparationCrossNodeIntegrationTest.GatewayConfiguration.class,
  EnvironmentHostPreparationCrossNodeIntegrationTest.OwnerTlsConfiguration.class
})
class EnvironmentHostPreparationCrossNodeIntegrationTest extends WebPostgresTestSupport {

  private static final String SECRET = "host-preparation-cross-node-test-secret";
  private static final String PASSWORD = "host-preparation-test-password";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  // PostgresNotificationBus keeps its control and realtime LISTEN connections checked out.
  private static final int LISTEN_CONNECTIONS = 2;
  private static final Path TLS_DIR;
  private static final Path KEY_STORE;
  private static final Path TRUST_STORE;
  private static final int OWNER_TLS_PORT;
  private static final URI OWNER_INTERNAL_ORIGIN;

  static {
    try {
      TLS_DIR = Files.createTempDirectory("host-preparation-tls-");
      KEY_STORE = TLS_DIR.resolve("node.p12");
      TRUST_STORE = TLS_DIR.resolve("trust.p12");
      generateTlsStores();
      try (var socket = new ServerSocket(0)) {
        OWNER_TLS_PORT = socket.getLocalPort();
      }
      OWNER_INTERNAL_ORIGIN = URI.create("https://localhost:" + OWNER_TLS_PORT);
    } catch (Exception failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  @DynamicPropertySource
  static void clusterProperties(DynamicPropertyRegistry registry) {
    registry.add("server.address", () -> "127.0.0.1");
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
                        "{\"name\":\"cross-node-local\",\"driver\":\"local\",\"environmentId\":\""
                            + envId
                            + "\",\"runtime\":\"claude\",\"nativeAgent\":\"fixture-profile\",\"tools\":[],\"skills\":[],\"subagentIds\":[],\"launchArgs\":[]}")),
            201);
    UUID localAgentId = UUID.fromString(localAgent.required("id").asString());
    JsonNode unsupportedAgent =
        send(
            secondClient,
            request(secondOrigin, "/api/platform/agents")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"name\":\"cross-node-unsupported\",\"driver\":\"local\",\"environmentId\":\""
                            + envId
                            + "\",\"runtime\":\"opencode\",\"tools\":[],\"skills\":[],\"subagentIds\":[],\"launchArgs\":[]}")),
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
            "select cluster_node_id from environment_connection where environment_id=?",
            UUID.class,
            UUID.fromString(envId)));
    assertEquals(
        cwd.toAbsolutePath().toString(),
        jdbc.queryForObject(
            "select cwd from chat_space_item where session_id=?", String.class, sessionId));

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
    String effective = hostRules(sessionId);
    assertTrue(effective.contains("cross-node-host-rule-marker"), effective);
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
    assertEquals(effective, hostRules(ownerSession));
    assertNotNull(ownerTurn.required("turnId"));

    // Fork probes the same owner directly from the other Studio node.
    String turnEndId =
        jdbc.queryForObject(
            "select id::text from harness_entry where session_id=? and kind='TURN_END' order by sequence desc limit 1",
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
            "select cwd from chat_space_item where session_id=?",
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
    assertEquals(effective, hostRules(scheduledSession));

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
    assertEquals("1.2.3", localEvidence.required("runtimeVersion").asString());
    assertTrue(localEvidence.path("runtimeCapabilities").path("compact").asBoolean());
    String nativeSession = boundNativeSession(localTurn);
    assertEquals("host-routing-native-session", nativeSession);

    String compactTurn = compactLocalTurn(secondClient, secondOrigin, threadPath);
    awaitLocalCompletion(compactTurn);
    assertEquals(nativeSession, boundNativeSession(compactTurn));
    assertEquals(List.of("NATIVE_COMPACTION"), nativeTurnEntries(compactTurn));
    JsonNode compactEvidence = localTurnParameters(compactTurn);
    assertEquals("1.2.3", compactEvidence.required("runtimeVersion").asString());
    assertTrue(compactEvidence.path("runtimeCapabilities").path("compact").asBoolean());

    String ownerThreadPath = "/api/harness/threads/" + ownerThread;
    String ownerLocal = startLocalTurn(ownerClient(), ownerOrigin, ownerThreadPath, localAgentId);
    awaitLocalCompletion(ownerLocal);
    assertSameRuntimeEvidence(localEvidence, localTurnParameters(ownerLocal));
    String ownerCompact = compactLocalTurn(ownerClient(), ownerOrigin, ownerThreadPath);
    awaitLocalCompletion(ownerCompact);
    assertSameRuntimeEvidence(compactEvidence, localTurnParameters(ownerCompact));

    int turnsBeforeUnsupported =
        jdbc.queryForObject(
            "select count(*) from harness_entry where kind='TURN_START'", Integer.class);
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
            "select count(*) from harness_entry where kind='TURN_START'", Integer.class));

    // Missing owner connectivity fails before the session is admitted or committed.
    int sessionsBeforeFailure =
        jdbc.queryForObject("select count(*) from harness_session", Integer.class);
    int turnsBeforeFailure =
        jdbc.queryForObject(
            "select count(*) from harness_entry where kind='TURN_START'", Integer.class);
    jdbc.update("delete from cluster_node where id=?", ownerNode);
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
    assertEquals(
        sessionsBeforeFailure,
        jdbc.queryForObject("select count(*) from harness_session", Integer.class));
    assertEquals(
        turnsBeforeFailure,
        jdbc.queryForObject(
            "select count(*) from harness_entry where kind='TURN_START'", Integer.class));
  }

  @AfterAll
  static void cleanupTls() {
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
      jdbc.update("delete from cluster_node where id=?", node);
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
        .header("Cookie", adminCookieHeader(origin));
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
              "select exists(select 1 from environment_connection where environment_id=? and status='READY' and lease_until > statement_timestamp() and enabled_capabilities @> jsonb_build_array(cast(? as text)))",
              Boolean.class,
              UUID.fromString(environment),
              EnvironmentCapabilityIds.HOST_DIRECTORIES.value()))) {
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

  private String hostRules(UUID session) throws Exception {
    return jdbc.queryForObject(
        "select payload #>> '{sections,6-host-rules}' from harness_entry where session_id=? and kind='SYSTEM' order by sequence desc limit 1",
        String.class,
        session);
  }

  private UUID localRunId(String turn) {
    return jdbc.queryForObject(
        """
        select x.execution_id from harness_execution_exit x
        join harness_entry e on e.id = x.turn_start_entry_id
        where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
        order by x.created_at desc limit 1
        """,
        UUID.class,
        turn);
  }

  private UUID localRunIdOrNull(String turn) {
    return jdbc
        .query(
            """
            select x.execution_id from harness_execution_exit x
            join harness_entry e on e.id = x.turn_start_entry_id
            where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
            order by x.created_at desc limit 1
            """,
            (rs, row) -> rs.getObject(1, UUID.class),
            turn)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private JsonNode localTurnParameters(String turn) throws Exception {
    return JSON.readTree(
        jdbc.queryForObject(
            """
            select b.preparation #> '{local}' from harness_execution_exit x
            join local_thread_binding b on b.thread_id = x.thread_id
            join harness_entry e on e.id = x.turn_start_entry_id
            where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
            order by x.created_at desc limit 1
            """,
            String.class,
            turn));
  }

  private void awaitLocalCompletion(String turn) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    while (System.nanoTime() < deadline) {
      boolean cleaned = localCleaned(turn);
      if ("SUCCEEDED".equals(localTerminalStatus(turn))
          && "REMOTE_ACKNOWLEDGED".equals(localExitState(turn))
          && cleaned
          && localIdleBound(turn)) {
        return;
      }
      Thread.sleep(100);
    }
    assertEquals("SUCCEEDED", localTerminalStatus(turn));
    assertEquals("REMOTE_ACKNOWLEDGED", localExitState(turn));
    assertTrue(localCleaned(turn), "completed Local turn must delete its execution row and Work");
    assertTrue(localIdleBound(turn), "completed Local turn must leave an idle native binding");
  }

  private String localTerminalStatus(String turn) {
    return jdbc
        .query(
            """
            select e.payload ->> 'outcome' from harness_execution_exit x
            join harness_entry start_entry on start_entry.id = x.turn_start_entry_id
            join harness_entry e on e.kind = 'TURN_END'
              and (e.payload ->> 'turnStartEntryId')::uuid = start_entry.id
            where x.kind = 'LOCAL_TURN' and start_entry.payload #>> '{identity,turnId}' = ?
            order by x.created_at desc, e.sequence desc limit 1
            """,
            (rs, row) -> {
              String outcome = rs.getString(1);
              return switch (outcome) {
                case "COMPLETED" -> "SUCCEEDED";
                case "FAILED" -> "FAILED";
                case "STOPPED", "CANCELLED" -> "CANCELLED";
                default -> outcome;
              };
            },
            turn)
        .stream()
        .findFirst()
        .orElse("");
  }

  private String localExitState(String turn) {
    return jdbc
        .query(
            """
            select x.status from harness_execution_exit x
            join harness_entry e on e.id = x.turn_start_entry_id
            where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
            order by x.created_at desc limit 1
            """,
            (rs, row) -> rs.getString(1),
            turn)
        .stream()
        .findFirst()
        .orElse("");
  }

  private boolean localCleaned(String turn) {
    UUID runId = localRunIdOrNull(turn);
    if (runId == null) {
      return false;
    }
    Boolean cleaned =
        jdbc.queryForObject(
            """
            select not exists(select 1 from local_turn_execution where id = ?)
              and not exists(select 1 from durable_work where target_kind = 'LOCAL_TURN' and target_id = ?)
            """,
            Boolean.class,
            runId,
            runId);
    return Boolean.TRUE.equals(cleaned);
  }

  private boolean localIdleBound(String turn) {
    UUID runId = localRunIdOrNull(turn);
    if (runId == null) {
      return false;
    }
    UUID end =
        jdbc
            .query(
                """
                select e.id from harness_execution_exit x
                join harness_entry start_entry on start_entry.id = x.turn_start_entry_id
                join harness_entry e on e.kind = 'TURN_END'
                  and (e.payload ->> 'turnStartEntryId')::uuid = start_entry.id
                where x.execution_id = ?
                order by e.sequence desc limit 1
                """,
                (rs, row) -> rs.getObject(1, UUID.class),
                runId)
            .stream()
            .findFirst()
            .orElse(null);
    if (end == null) {
      return false;
    }
    UUID head =
        jdbc
            .query(
                """
                select b.last_head_entry_id from local_thread_binding b
                join harness_execution_exit x on x.thread_id = b.thread_id
                where x.execution_id = ? and b.native_session_id is not null
                """,
                (rs, row) -> rs.getObject(1, UUID.class),
                runId)
            .stream()
            .findFirst()
            .orElse(null);
    return end.equals(head);
  }

  private String boundNativeSession(String turn) {
    return jdbc.queryForObject(
        """
        select b.native_session_id from local_thread_binding b
        join harness_execution_exit x on x.thread_id = b.thread_id
        join harness_entry e on e.id = x.turn_start_entry_id
        where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
        order by x.created_at desc limit 1
        """,
        String.class,
        turn);
  }

  private List<String> nativeTurnEntries(String turn) {
    return jdbc.queryForList(
        """
        select e.kind from harness_entry start_entry
          join harness_execution_exit x on x.turn_start_entry_id = start_entry.id
          join harness_entry end_entry on end_entry.kind = 'TURN_END'
            and (end_entry.payload ->> 'turnStartEntryId')::uuid = start_entry.id
          join harness_entry e on e.session_id = start_entry.session_id
            and e.sequence > start_entry.sequence and e.sequence < end_entry.sequence
        where x.execution_id = ? order by e.sequence
        """,
        String.class,
        localRunId(turn));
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
    assertEquals(first.required("runtimeVersion"), second.required("runtimeVersion"));
    assertEquals(first.required("runtimeCapabilities"), second.required("runtimeCapabilities"));
  }

  private String turnBody(String head, UUID agentId) {
    var content = JSON.createObjectNode().put("type", "TEXT").put("text", "host routing test");
    return JSON.createObjectNode()
        .put("expectedHeadEntryId", head)
        .put("agentId", agentId.toString())
        .set("contents", JSON.createArrayNode().add(content))
        .toString();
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
              "select count(*) from harness_entry where session_id=? and kind='TURN_END'",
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
      if (Files.isRegularFile(current.resolve("environment/go.mod"))) {
        return current;
      }
    }
    throw new IllegalStateException("Repository root not found");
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

  @Configuration(proxyBeanMethods = false)
  static class OwnerTlsConfiguration {
    @Bean
    JettyServerCustomizer ownerRpcTlsConnector() {
      return server -> {
        var ssl = new SslContextFactory.Server();
        ssl.setKeyStorePath(KEY_STORE.toAbsolutePath().toString());
        ssl.setKeyStorePassword(PASSWORD);
        var https = new HttpConfiguration();
        https.addCustomizer(new SecureRequestCustomizer());
        var connector =
            new ServerConnector(
                server,
                new SslConnectionFactory(ssl, "http/1.1"),
                new HttpConnectionFactory(https));
        connector.setHost("127.0.0.1");
        connector.setPort(OWNER_TLS_PORT);
        server.addConnector(connector);
      };
    }
  }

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
