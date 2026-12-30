package fun.fengwk.kkstudio.web.environment.cluster;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.zaxxer.hikari.HikariDataSource;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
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
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceScheduleDispatcher;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource;
import fun.fengwk.kkstudio.platform.cluster.JdbcClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;
import fun.fengwk.kkstudio.web.WebTestIds;
import fun.fengwk.kkstudio.web.daemon.LocalRunOutcomes;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.work.WorkClaim;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Cross-node host preparation with a real READY Go Daemon and shared PostgreSQL. */
@Import({
  EnvironmentHostPreparationCrossNodeIntegrationTest.GatewayConfiguration.class,
  EnvironmentHostPreparationCrossNodeIntegrationTest.OwnerTlsConfiguration.class,
  EnvironmentHostPreparationCrossNodeIntegrationTest.SharedBackends.class
})
class EnvironmentHostPreparationCrossNodeIntegrationTest extends WebPostgresTestSupport {

  private static final String SECRET = "host-preparation-cross-node-test-secret";
  private static final String PASSWORD = "host-preparation-test-password";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  // PostgresNotificationBus keeps its control and realtime LISTEN connections checked out.
  private static final int LISTEN_CONNECTIONS = 2;
  private static final InMemoryS3StorageService STORAGE = new InMemoryS3StorageService();
  private static final UpstreamRepositories UPSTREAM = new UpstreamRepositories();
  private static final String SKILL_REPOSITORIES = "/api/platform/skill-repositories";
  private static final String AGENTS = "/api/platform/agents";
  private static final String SKILL_REPOSITORY = "https://git.example.com/team/skills.git";
  private static final String GUEST_REPOSITORY = "https://git.example.com/guest/skills.git";
  private static final String COMMIT_1 = "1".repeat(40);
  private static final String COMMIT_2 = "2".repeat(40);
  private static final String LEFTOVER = "leftover";
  private static final String MODEL_CONFIG =
      "{\"limit\":{\"context\":32768,\"output\":4096},\"abilities\":{\"tools\":true,"
          + "\"reasoning\":false,\"inputModalities\":[\"TEXT\"]},\"pricing\":{\"base\":"
          + "{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\",\"cacheWrite\":\"0\","
          + "\"cacheWriteByTtl\":{},\"reasoning\":\"0\"},\"rules\":[],\"changes\":[]},"
          + "\"defaultVariant\":\"default\",\"variants\":[{\"id\":\"default\","
          + "\"promptCacheRetention\":\"NONE\"}]}";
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
  // Tests starting this singleton must dirty the owner context: stop() is irreversible.
  @Autowired private HarnessWorkDispatcher ownerWorkers;
  @Autowired private GatewayConfiguration ownerGateway;
  @Autowired private HikariDataSource ownerPool;
  @Autowired private StudioAccountService accounts;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID ownerNodeInstanceId;

  private ConfigurableApplicationContext secondContext;
  private Process daemon;
  private final HttpClient ownerHttpClient = HttpClient.newHttpClient();
  private HttpClient secondClient;
  @TempDir private Path fixture;
  private Path daemonLog;
  private boolean workersStarted;
  private boolean ownerWorkersStarted;

  @Test
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
  void independentClientsRaceAndReplayOneTurnAcrossNodes() throws Exception {
    URI owner = startNodes();
    DaemonHost host = provisionDaemon(owner, "turn-replay");
    startDaemon(host);
    var peerGateway = secondContext.getBean(GatewayConfiguration.class);
    int before = ownerGateway.runs.get() + peerGateway.runs.get();
    try (var scenario = new CrossNodeTurnReplay(jdbc, owner, secondOrigin(), trustSslContext())) {
      // Do not borrow the Daemon owner's last connection for the concurrency gate.
      var gate =
          new SimpleDriverDataSource(
              new Driver(), sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
      var turn = scenario.submitConcurrently(host.environmentId(), fixture.resolve("home"), gate);
      ownerWorkers.start();
      ownerWorkersStarted = true;
      workersStart();
      awaitTurnEnd(turn.sessionId());
      awaitExecutionTreeIdle(turn.threadId());
      scenario.verifyReplayAfterExecution(turn);
      assertEquals(before + 1, ownerGateway.runs.get() + peerGateway.runs.get());
    }
  }

  @Test
  void recoversRealManagedCheckoutAfterPreparingNodeExitsBeforeAdmission() throws Exception {
    var preparing = new CheckoutRecoveryProbe(true);
    URI owner = startNodes(preparing);
    UUID preparingNode = secondNodeId();
    DaemonHost host = provisionDaemon(owner, "creation-recovery");
    startDaemon(host);
    URI originalOrigin = secondOrigin();
    String space =
        send(secondClient, request(originalOrigin, "/api/chat-spaces").GET(), 200)
            .get(0)
            .required("id")
            .asString();
    Long agent =
        jdbc.queryForObject(
            """
        select id from agent where name='default-assistant'
          and owner_user_id=(select id from studio_user where username='kkstudio')
        """,
            Long.class);
    UUID key = UUID.randomUUID();
    String url = "/api/chat-spaces/" + space + "/sessions";
    String body =
        JSON.createObjectNode()
            .put("title", "Checkout recovery")
            .put("environmentId", host.environmentId())
            .put("workspaceMode", "MANAGED")
            .put("agentId", agent.toString())
            .toString();
    var lost = send(secondClient, sessionCreation(originalOrigin, url, key, body), 409);
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE, lost.required("reason").asString());
    var written = Objects.requireNonNull(preparing.written.get(), "Daemon did not finish PREPARE");
    var target = written.target();
    var checkout = written.checkout();
    verify(preparing.workspace).available(target.host());
    verify(preparing.workspace).prepare(target);
    verify(preparing.workspace).inspect(target);
    verifyNoMoreInteractions(preparing.workspace);

    assertEquals(
        1,
        jdbc.queryForObject(
            """
        select count(*) from chat_space_creation
        where space_id=? and kind='SESSION' and request_key=? and state='PREPARING'
          and session_id=? and thread_id=? and checkout_environment_id=?
          and checkout_daemon_instance_id=? and lease_until > clock_timestamp()
        """,
            Integer.class,
            Long.valueOf(space),
            key,
            target.sessionId(),
            target.threadId(),
            target.host().environmentId().value(),
            target.host().daemonInstanceId()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_session where session_id=?",
            Integer.class,
            target.sessionId()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from harness_thread where id=?", Integer.class, target.threadId()));
    // This Git worktree link came from the real Daemon, not from the test.
    Path gitLink = Path.of(checkout.directory()).resolve(".git");
    var before = Files.readAttributes(gitLink, BasicFileAttributes.class);
    assertTrue(before.isRegularFile());
    String link = Files.readString(gitLink);
    assertTrue(link.startsWith("gitdir: "));

    HttpClient originalClient = secondClient;
    HttpClient ownerHttp = ownerClient();
    closeSecondNode();
    assertTrue(originalClient.isTerminated());
    assertEquals(ownerHttp, ownerClient());
    send(ownerHttp, request(owner, "/api/chat-spaces").GET(), 200);
    assertEquals(
        1,
        jdbc.update(
            """
        update chat_space_creation set lease_until=clock_timestamp()-interval '1 second'
        where space_id=? and kind='SESSION' and request_key=? and state='PREPARING'
        """,
            Long.valueOf(space),
            key));
    var recovering = new CheckoutRecoveryProbe(false);
    startSecondNode(recovering);
    assertNotEquals(originalClient, secondClient);
    assertNotEquals(preparingNode, secondNodeId());
    URI recoveryOrigin = secondOrigin();
    var created = send(secondClient, sessionCreation(recoveryOrigin, url, key, body), 200);
    assertEquals(target.sessionId().toString(), created.required("sessionId").asString());
    assertEquals(target.threadId().toString(), created.required("threadId").asString());
    assertEquals(created, send(secondClient, sessionCreation(recoveryOrigin, url, key, body), 200));
    verify(recovering.workspace, only()).inspect(target);
    assertEquals(
        new HostWorkspace.Status(checkout.directory(), checkout.commit(), null),
        recovering.inspected.get());
    assertEquals(
        checkout.commit(),
        jdbc.queryForObject(
            """
        select initial_commit from chat_space_thread_workspace where session_id=? and thread_id=? and cwd=?
        """,
            String.class,
            target.sessionId(),
            target.threadId(),
            checkout.directory()));
    assertEquals(
        1,
        jdbc.queryForObject(
            """
        select count(*) from chat_space_session where space_id=? and environment_id=?
        """,
            Integer.class,
            Long.valueOf(space),
            target.host().environmentId().value()));
    assertEquals(
        "ACCEPTED",
        jdbc.queryForObject(
            """
        select state from chat_space_creation where space_id=? and kind='SESSION' and request_key=?
        """,
            String.class,
            Long.valueOf(space),
            key));
    var after = Files.readAttributes(gitLink, BasicFileAttributes.class);
    assertEquals(before.fileKey(), after.fileKey());
    assertEquals(before.lastModifiedTime(), after.lastModifiedTime());
    assertEquals(link, Files.readString(gitLink));
  }

  private HttpRequest.Builder sessionCreation(URI origin, String path, UUID key, String body) {
    return request(origin, path)
        .header("Idempotency-Key", key.toString())
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body));
  }

  @Test
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
  void preparesSessionsAndTurnsThroughNonOwnerNode() throws Exception {
    URI ownerOrigin = startNodes();
    URI secondOrigin = secondOrigin();
    UUID ownerNode = ownerNodeInstanceId;

    Path cwd = Files.createDirectory(fixture.resolve("work"));
    Path globalRules =
        Files.createDirectories(fixture.resolve("home/.agents")).resolve("AGENTS.md");
    Files.writeString(globalRules, "cross-node-host-rule-marker\n");

    DaemonHost host = provisionDaemon(ownerOrigin, "host-routing");
    startDaemon(host);
    String envId = host.environmentId();
    Path distribution = host.distribution();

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
                "/api/chat-spaces/"
                    + WebTestIds.nextId()
                    + "/environments/"
                    + envId
                    + "/directories")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")),
        404);
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = (select id from studio_user where username='kkstudio') and name='default-assistant'",
            Long.class);
    JsonNode localAgent =
        send(
            secondClient,
            request(secondOrigin, "/api/platform/agents")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"name\":\"cross-node-local\",\"driver\":\"local\",\"environmentId\":\""
                            + envId
                            + "\",\"runtime\":\"claude\",\"nativeAgent\":\"fixture-profile\",\"tools\":[],\"skillIds\":[],\"useProjectSkills\":false,\"allowDelegation\":false,\"subagentIds\":[],\"launchArgs\":[]}")),
            201);
    Long localAgentId = Long.valueOf(localAgent.required("id").asString());
    JsonNode unsupportedAgent =
        send(
            secondClient,
            request(secondOrigin, "/api/platform/agents")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"name\":\"cross-node-unsupported\",\"driver\":\"local\",\"environmentId\":\""
                            + envId
                            + "\",\"runtime\":\"opencode\",\"tools\":[],\"skillIds\":[],\"useProjectSkills\":false,\"allowDelegation\":false,\"subagentIds\":[],\"launchArgs\":[]}")),
            201);
    Long unsupportedAgentId = Long.valueOf(unsupportedAgent.required("id").asString());

    String createBody =
        JSON.createObjectNode()
            .put("title", "B-created")
            .put("environmentId", envId)
            .put("cwd", cwd.toAbsolutePath().toString())
            .put("workspaceMode", "EXISTING")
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
    Long sessionId = Long.valueOf(created.required("sessionId").asString());
    Long threadId = Long.valueOf(created.required("threadId").asString());
    assertEquals(
        ownerNode,
        jdbc.queryForObject(
            "select cluster_node_id from environment_connection where environment_id=?",
            UUID.class,
            Long.valueOf(envId)));
    assertEquals(
        cwd.toAbsolutePath().toString(),
        jdbc.queryForObject(
            "select cwd from chat_space_session where session_id=?", String.class, sessionId));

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
    assertNotNull(started.required("controlId"));

    // The owner node produces the same host rule evidence when it handles its own request.
    JsonNode ownerCreated =
        send(
            ownerClient(),
            request(ownerOrigin, "/api/chat-spaces/" + spaceId + "/sessions")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(createBody)),
            200);
    Long ownerSession = Long.valueOf(ownerCreated.required("sessionId").asString());
    Long ownerThread = Long.valueOf(ownerCreated.required("threadId").asString());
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
    assertNotNull(ownerTurn.required("controlId"));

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
            .put("workspaceMode", "EXISTING")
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
            "select cwd from chat_space_session where session_id=?",
            String.class,
            Long.valueOf(fork.required("sessionId").asString())));
    assertEquals(
        "READY",
        jdbc.queryForObject(
            "select status from environment_connection where environment_id=?",
            String.class,
            Long.valueOf(envId)));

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
             "target":{"type":"NEW_SESSION","environmentId":"%s","workspaceMode":"EXISTING","cwd":"%s"}}
            """
                            .formatted(agentId, envId, cwd.toAbsolutePath()))),
            200);
    Long scheduleId = Long.valueOf(schedule.required("id").asString());
    ChatSpaceScheduleDispatcher schedules =
        secondContext.getBean(ChatSpaceScheduleDispatcher.class);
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
    Long scheduledThread = Long.valueOf(run.required("outputThreadId").asString());
    Long scheduledSession =
        jdbc.queryForObject(
            "select session_id from harness_thread where id=?", Long.class, scheduledThread);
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
            "select count(*) from harness_entry where kind in ('TURN_START','NATIVE_LAUNCH')",
            Integer.class);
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
            "select count(*) from harness_entry where kind in ('TURN_START','NATIVE_LAUNCH')",
            Integer.class));

    // Missing owner connectivity fails before the session is admitted or committed.
    int sessionsBeforeFailure =
        jdbc.queryForObject("select count(*) from harness_session", Integer.class);
    int turnsBeforeFailure =
        jdbc.queryForObject(
            "select count(*) from harness_entry where kind in ('TURN_START','NATIVE_LAUNCH')",
            Integer.class);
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
            "select count(*) from harness_entry where kind in ('TURN_START','NATIVE_LAUNCH')",
            Integer.class));
  }

  /** The library, its upstream and Daemon files stay consistent while B serves every request. */
  @Test
  void synchronizesLibrarySkillsThroughNonOwnerNode() throws Exception {
    UPSTREAM.publish(
        SKILL_REPOSITORY,
        COMMIT_1,
        skill(
            "notes",
            "Review Notes",
            "first description",
            Map.of("scripts/run.sh", "#!/bin/sh\necho first\n", "old.md", "first only")),
        skill("deploy", "Deploy", "never selected", Map.of()));
    URI owner = startNodes();
    URI second = secondOrigin();
    DaemonHost host = provisionDaemon(owner, "skill-routing");
    Path skills = Files.createDirectory(host.card().resolve("skills"));
    // Nothing selects this leftover, so coming online is enough to delete it.
    Files.createDirectory(skills.resolve(LEFTOVER));
    startDaemon(host);
    awaitSkillDirectories(skills, Set.of());

    Files.createDirectory(skills.resolve(LEFTOVER));
    JsonNode available = post(second, SKILL_REPOSITORIES + "/preview", previewBody(null), 200);
    assertEquals(
        List.of("AVAILABLE", "AVAILABLE"),
        available.required("skills").findValuesAsString("change"));
    JsonNode saved =
        post(second, SKILL_REPOSITORIES, saveBody(available, List.of("notes", "deploy")), 200);
    String repositoryId = saved.required("id").asString();
    String notes = skillId(saved, "notes");
    String deploy = skillId(saved, "deploy");
    // Adding only new skills triggers no cleanup; the next turn reconciles the directory.
    assertEquals(Set.of(LEFTOVER), skillDirectories(skills));

    JsonNode agent = post(second, AGENTS, skillAgent("cross-node-skills", List.of(notes)), 201);
    Long agentId = Long.valueOf(agent.required("id").asString());
    assertEquals(
        List.of(notes), agent.required("skillIds").valueStream().map(JsonNode::asString).toList());
    assertTrue(agent.required("useProjectSkills").asBoolean());
    Path cwd = Files.createDirectory(fixture.resolve("work"));
    Path projectSkill = Files.createDirectories(cwd.resolve(".agents/skills/local"));
    Files.writeString(
        projectSkill.resolve("SKILL.md"), skillMarkdown("Project Notes", "project description"));
    String spaceId =
        send(secondClient, request(second, "/api/chat-spaces").GET(), 200)
            .get(0)
            .required("id")
            .asString();
    String sessionBody =
        JSON.createObjectNode()
            .put("title", "skills")
            .put("environmentId", host.environmentId())
            .put("cwd", cwd.toString())
            .put("workspaceMode", "EXISTING")
            .put("agentId", agentId.toString())
            .toString();
    JsonNode session = post(second, "/api/chat-spaces/" + spaceId + "/sessions", sessionBody, 200);
    Long sessionId = Long.valueOf(session.required("sessionId").asString());
    String thread = "/api/harness/threads/" + session.required("threadId").asString();
    workersStart();

    // The turn installs exactly the selected skill and reads it back through agent.context.
    runTurn(second, thread, sessionId, agentId);
    Path installed = skills.resolve(notes);
    String prompt = skillsPrompt(sessionId);
    assertTrue(prompt.contains("<skill name=\"Review Notes\""), prompt);
    assertTrue(prompt.contains("first description"), prompt);
    assertTrue(prompt.contains(installed.resolve("SKILL.md").toString()), prompt);
    assertTrue(prompt.contains("<skill name=\"Project Notes\""), prompt);
    assertFalse(prompt.contains("Deploy"), prompt);
    assertEquals(Set.of(notes), skillDirectories(skills));
    String firstDigest = UPSTREAM.digest(SKILL_REPOSITORY, "notes");
    Map<String, String> onlyFirst = Map.of(notes, firstDigest);
    assertEquals(onlyFirst, installedSkills(second, host));
    assertEquals(onlyFirst, installedSkills(owner, host));
    Map<String, String> pristine = fileTree(skills);
    Path script = installed.resolve("scripts/run.sh");
    assertTrue(Files.isExecutable(script));

    // Listing reports an outdated copy as it is and changes nothing, on either node.
    Path record = installed.resolve(".kk-studio-skill.json");
    String outdated = "0".repeat(64);
    String original = Files.readString(record);
    assertTrue(original.contains(firstDigest), original);
    Files.writeString(record, original.replace(firstDigest, outdated));
    Files.writeString(script, "changed on the host");
    Files.writeString(installed.resolve("generated.txt"), "written by the skill");
    Files.createDirectory(skills.resolve(LEFTOVER));
    Map<String, String> stale = fileTree(skills);
    assertEquals(Map.of(notes, outdated), installedSkills(second, host));
    assertEquals(Map.of(notes, outdated), installedSkills(owner, host));
    assertEquals(stale, fileTree(skills));

    // A manual sync replaces the whole directory and still installs nothing new.
    assertEquals(onlyFirst, digests(post(second, host.path("/sync-skills"), "", 200)));
    assertEquals(pristine, fileTree(skills));
    assertTrue(Files.isExecutable(script));

    verifySkillAccess(owner, second, spaceId, host, skills, notes);

    // Confirming an upstream update refreshes the installed copy without waiting for a turn.
    UPSTREAM.publish(
        SKILL_REPOSITORY,
        COMMIT_2,
        skill(
            "notes",
            "Review Notes",
            "second description",
            Map.of("scripts/run.sh", "#!/bin/sh\necho second\n")),
        skill("deploy", "Deploy", "never selected", Map.of()));
    JsonNode update = post(second, SKILL_REPOSITORIES + "/preview", previewBody(repositoryId), 200);
    assertEquals(COMMIT_2, update.required("commitId").asString());
    assertEquals(onlyFirst, installedSkills(second, host));
    JsonNode updated =
        post(second, SKILL_REPOSITORIES, saveBody(update, List.of("notes", "deploy")), 200);
    assertEquals(notes, skillId(updated, "notes"));
    Map<String, String> onlySecond = Map.of(notes, UPSTREAM.digest(SKILL_REPOSITORY, "notes"));
    assertNotEquals(onlyFirst, onlySecond);
    awaitInstalled(second, host, onlySecond);
    assertEquals("#!/bin/sh\necho second\n", Files.readString(script));
    assertFalse(Files.exists(installed.resolve("old.md")));
    runTurn(second, thread, sessionId, agentId);
    prompt = skillsPrompt(sessionId);
    assertTrue(prompt.contains("second description"), prompt);
    assertFalse(prompt.contains("first description"), prompt);

    // Replacing the selection deletes the old skill at once; the next turn installs the new one.
    agent = updateSelection(second, agent, List.of(deploy));
    awaitSkillDirectories(skills, Set.of());
    runTurn(second, thread, sessionId, agentId);
    assertEquals(
        Map.of(deploy, UPSTREAM.digest(SKILL_REPOSITORY, "deploy")), installedSkills(second, host));
    updateSelection(second, agent, List.of());
    awaitSkillDirectories(skills, Set.of());
    assertEquals(Map.of(), installedSkills(second, host));
    assertEquals(Map.of(), installedSkills(owner, host));
    runTurn(second, thread, sessionId, agentId);
    prompt = skillsPrompt(sessionId);
    assertTrue(prompt.contains("<skill name=\"Project Notes\""), prompt);
    assertFalse(prompt.contains("Review Notes"), prompt);
    assertFalse(prompt.contains("Deploy"), prompt);
    assertEquals(Set.of(), skillDirectories(skills));

    assertTrue(
        STORAGE.networkCalls().stream()
            .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive));
    assertEquals(
        host.nodeInstanceId(),
        jdbc.queryForObject(
            "select cluster_node_id from environment_connection where environment_id=?",
            UUID.class,
            Long.valueOf(host.environmentId())));
  }

  /** Only the owner manages the host; another user's skill may stay only while they share it. */
  private void verifySkillAccess(
      URI owner, URI second, String spaceId, DaemonHost host, Path skills, String ownSkill)
      throws Exception {
    Long guestId = accounts.create("skill-guest", "password-123", StudioRole.USER).id();
    String guest = accounts.login("skill-guest", "password-123").token();
    UPSTREAM.publish(
        GUEST_REPOSITORY, COMMIT_1, skill("guest", "Guest Skill", "guest description", Map.of()));
    JsonNode preview =
        JSON.readTree(
            exchange(
                    second,
                    guest,
                    "POST",
                    SKILL_REPOSITORIES + "/preview",
                    JSON.createObjectNode().put("repository", GUEST_REPOSITORY).toString())
                .body());
    var guestSaved =
        exchange(second, guest, "POST", SKILL_REPOSITORIES, saveBody(preview, List.of("guest")));
    assertEquals(200, guestSaved.statusCode(), guestSaved.body());
    String guestSkill = skillId(JSON.readTree(guestSaved.body()), "guest");
    var guestEnvironment =
        exchange(
            second,
            guest,
            "POST",
            "/api/platform/environments",
            "{\"name\":\"guest-host\",\"daemonConfig\":{}}");
    assertEquals(201, guestEnvironment.statusCode(), guestEnvironment.body());
    var guestAgent =
        exchange(
            second,
            guest,
            "POST",
            AGENTS,
            guestAgent(
                JSON.readTree(guestEnvironment.body()).required("id").asString(), guestSkill));
    assertEquals(201, guestAgent.statusCode(), guestAgent.body());
    // Catalog ownership is checked before a selection can reach any host.
    post(second, AGENTS, skillAgent("foreign-skill", List.of(guestSkill)), 400);

    Map<String, String> before = fileTree(skills);
    assertSkillEndpoints(owner, second, host, null, 401);
    assertSkillEndpoints(owner, second, host, guest, 404);
    SkillRelay relay = secondContext.getBean(SkillRelay.class);
    HostStamp stamp =
        secondContext
            .getBean(EnvironmentHostQueries.class)
            .ready(EnvironmentId.parse(host.environmentId()))
            .orElseThrow();
    List<Long> required = List.of(Long.valueOf(guestSkill));
    var denied = assertThrows(DomainException.class, () -> relay.sync(stamp, required, false));
    assertEquals("SKILL_NOT_ALLOWED", denied.reason());
    assertEquals(before, fileTree(skills));

    String member = "/api/chat-spaces/" + spaceId + "/members/" + guestId;
    var joined = exchange(second, adminToken(), "PUT", member, "{\"role\":\"MEMBER\"}");
    assertEquals(200, joined.statusCode(), joined.body());
    // Membership alone is not enough: the space must also share this Environment.
    denied = assertThrows(DomainException.class, () -> relay.sync(stamp, required, false));
    assertEquals("SKILL_NOT_ALLOWED", denied.reason());
    var shared =
        exchange(
            second,
            adminToken(),
            "PUT",
            "/api/chat-spaces/" + spaceId + "/environments/" + host.environmentId(),
            "");
    assertEquals(200, shared.statusCode(), shared.body());
    relay.sync(stamp, required, false);
    assertEquals(Set.of(ownSkill, guestSkill), skillDirectories(skills));
    assertSkillEndpoints(owner, second, host, guest, 404);
    var removed = exchange(second, adminToken(), "DELETE", member, "");
    assertEquals(200, removed.statusCode(), removed.body());
    awaitSkillDirectories(skills, Set.of(ownSkill));
    assertEquals(before, fileTree(skills));
  }

  @Test
  void unsharedEnvironmentUsesSharedAgentAndSubagentSkills() throws Exception {
    URI owner = startNodes();
    URI second = secondOrigin();
    DaemonHost host = provisionDaemon(owner, "unshared-agent-skill");
    Path skills = Files.createDirectory(host.card().resolve("skills"));
    startDaemon(host);
    awaitSkillDirectories(skills, Set.of());

    Long bobId = accounts.create("shared-bob", "password-123", StudioRole.USER).id();
    String bobToken = accounts.login("shared-bob", "password-123").token();
    Long providerId = nextId();
    Long modelId = nextId();
    jdbc.update(
        "insert into provider(id,owner_user_id,name,kind,base_url,credential)"
            + " values (?,?,?,'openai',?,?)",
        providerId,
        bobId,
        "bob-provider",
        "http://stub.local:8080/v1",
        "stub-key");
    jdbc.update(
        "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config)"
            + " values (?,?,?,'MODEL',?,?,?::jsonb)",
        modelId,
        bobId,
        "bob-model",
        providerId,
        "bob-wire",
        MODEL_CONFIG);

    UPSTREAM.publish(
        GUEST_REPOSITORY,
        COMMIT_1,
        skill("agent-skill", "Agent Skill", "agent skill description", Map.of()),
        skill("sub-skill", "Sub Skill", "subagent skill description", Map.of()));
    JsonNode preview =
        JSON.readTree(
            exchange(
                    second,
                    bobToken,
                    "POST",
                    SKILL_REPOSITORIES + "/preview",
                    JSON.createObjectNode().put("repository", GUEST_REPOSITORY).toString())
                .body());
    var savedResponse =
        exchange(
            second,
            bobToken,
            "POST",
            SKILL_REPOSITORIES,
            saveBody(preview, List.of("agent-skill", "sub-skill")));
    assertEquals(200, savedResponse.statusCode(), savedResponse.body());
    JsonNode saved = JSON.readTree(savedResponse.body());
    String agentSkill = skillId(saved, "agent-skill");
    String subSkill = skillId(saved, "sub-skill");

    JsonNode subagent =
        createBuiltinAgent(second, bobToken, "bob-subagent", modelId, List.of(subSkill), List.of());
    JsonNode sharedAgent =
        createBuiltinAgent(
            second,
            bobToken,
            "bob-agent",
            modelId,
            List.of(agentSkill),
            List.of(Long.valueOf(subagent.required("id").asString())));
    Long sharedAgentId = Long.valueOf(sharedAgent.required("id").asString());

    String spaceId =
        send(secondClient, request(second, "/api/chat-spaces").GET(), 200)
            .get(0)
            .required("id")
            .asString();
    var member =
        exchange(
            second,
            adminToken(),
            "PUT",
            "/api/chat-spaces/" + spaceId + "/members/" + bobId,
            "{\"role\":\"MEMBER\"}");
    assertEquals(200, member.statusCode(), member.body());
    var shared =
        exchange(
            second,
            bobToken,
            "PUT",
            "/api/chat-spaces/" + spaceId + "/agents/" + sharedAgentId,
            "");
    assertEquals(200, shared.statusCode(), shared.body());

    SkillRelay relay = secondContext.getBean(SkillRelay.class);
    HostStamp stamp =
        secondContext
            .getBean(EnvironmentHostQueries.class)
            .ready(EnvironmentId.parse(host.environmentId()))
            .orElseThrow();
    relay.sync(stamp, List.of(Long.valueOf(agentSkill), Long.valueOf(subSkill)), false);
    assertEquals(Set.of(agentSkill, subSkill), skillDirectories(skills));

    Path cwd = Files.createDirectory(fixture.resolve("work"));
    String sessionBody =
        JSON.createObjectNode()
            .put("title", "shared-agent-skills")
            .put("environmentId", host.environmentId())
            .put("cwd", cwd.toString())
            .put("workspaceMode", "EXISTING")
            .put("agentId", sharedAgentId.toString())
            .toString();
    JsonNode session = post(second, "/api/chat-spaces/" + spaceId + "/sessions", sessionBody, 200);
    Long sessionId = Long.valueOf(session.required("sessionId").asString());
    String thread = "/api/harness/threads/" + session.required("threadId").asString();
    workersStart();
    runTurn(second, thread, sessionId, sharedAgentId);
    String prompt = skillsPrompt(sessionId);
    assertTrue(prompt.contains("<skill name=\"Agent Skill\""), prompt);

    var environmentShared =
        exchange(
            second,
            adminToken(),
            "PUT",
            "/api/chat-spaces/" + spaceId + "/environments/" + host.environmentId(),
            "");
    assertEquals(200, environmentShared.statusCode(), environmentShared.body());
    Files.createDirectory(skills.resolve(LEFTOVER));
    var environmentUnshared =
        exchange(
            second,
            adminToken(),
            "DELETE",
            "/api/chat-spaces/" + spaceId + "/environments/" + host.environmentId(),
            "");
    assertEquals(200, environmentUnshared.statusCode(), environmentUnshared.body());
    awaitSkillDirectories(skills, Set.of(agentSkill, subSkill));

    var agentUnshared =
        exchange(
            second,
            bobToken,
            "DELETE",
            "/api/chat-spaces/" + spaceId + "/agents/" + sharedAgentId,
            "");
    assertEquals(200, agentUnshared.statusCode(), agentUnshared.body());
    awaitSkillDirectories(skills, Set.of());
  }

  private JsonNode createBuiltinAgent(
      URI origin,
      String token,
      String name,
      Long modelId,
      List<String> skillIds,
      List<Long> subagentIds)
      throws Exception {
    var body =
        JSON.createObjectNode()
            .put("name", name)
            .put("driver", "builtin")
            .put("defaultModelId", modelId.toString())
            .put("variant", "default")
            .put("useProjectSkills", true)
            .put("allowDelegation", false);
    body.set("tools", JSON.valueToTree(List.of("read")));
    body.set("skillIds", JSON.valueToTree(skillIds));
    body.set("subagentIds", JSON.valueToTree(subagentIds.stream().map(Object::toString).toList()));
    body.set("launchArgs", JSON.createArrayNode());
    var response = exchange(origin, token, "POST", AGENTS, body.toString());
    assertEquals(201, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private void assertSkillEndpoints(
      URI owner, URI second, DaemonHost host, String token, int status) throws Exception {
    for (URI origin : List.of(owner, second)) {
      var list = exchange(origin, token, "GET", host.path("/installed-skills"), "");
      assertEquals(status, list.statusCode(), list.body());
      var sync = exchange(origin, token, "POST", host.path("/sync-skills"), "");
      assertEquals(status, sync.statusCode(), sync.body());
    }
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
    try (AutoCloseable owner = () -> stopClient(ownerHttpClient);
        AutoCloseable second = this::closeSecondNode) {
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
    }
  }

  private static void stopClient(HttpClient client) throws InterruptedException {
    client.shutdownNow();
    assertTrue(client.awaitTermination(Duration.ofSeconds(5)), "HTTP client did not terminate");
  }

  private void closeSecondNode() throws InterruptedException {
    try {
      if (secondClient != null) {
        stopClient(secondClient);
        secondClient = null;
      }
    } finally {
      if (secondContext != null) {
        if (workersStarted) {
          secondContext.getBean(HarnessWorkDispatcher.class).stop();
          workersStarted = false;
        }
        UUID node = secondNodeId();
        secondContext.close();
        secondContext = null;
        jdbc.update("delete from cluster_node where id=?", node);
      }
    }
  }

  /** Starts B, registers A for internal RPC and returns A's public origin. */
  private URI startNodes() throws Exception {
    return startNodes(null);
  }

  private URI startNodes(@Nullable CheckoutRecoveryProbe probe) throws Exception {
    startSecondNode(probe);
    clusterNodes.registerLocalNode(OWNER_INTERNAL_ORIGIN, Duration.ofMinutes(30));
    assertNotEquals(ownerNodeInstanceId, secondNodeId());
    return URI.create("http://127.0.0.1:" + ownerPort);
  }

  /** One Environment owned by A, its card directory and the runtime beside its Daemon binary. */
  private record DaemonHost(
      String environmentId, UUID nodeInstanceId, Path card, Path distribution) {
    String path(String suffix) {
      return "/api/platform/environments/" + environmentId + suffix;
    }
  }

  private DaemonHost provisionDaemon(URI origin, String name) throws Exception {
    JsonNode env =
        send(
            ownerClient(),
            request(origin, "/api/platform/environments")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        JSON.createObjectNode()
                            .put("name", name)
                            .set("daemonConfig", JSON.createObjectNode())
                            .toString())),
            201);
    String envId = env.required("id").asString();
    DaemonBinary.BoundCard card =
        DaemonBinary.bind(
            ownerClient(), origin, adminCookieHeader(), envId, env.required("version").asString());
    Path directory = DaemonBinary.provisionCard(fixture.resolve("cards"), card);
    Path distribution = fixture.resolve("distribution");
    installLocalBridge(distribution);
    return new DaemonHost(envId, ownerNodeInstanceId, directory, distribution);
  }

  private void startDaemon(DaemonHost host) throws Exception {
    Path home = Files.createDirectories(fixture.resolve("home"));
    Path binary = DaemonBinary.build(repositoryRoot(), host.distribution().resolve("kk-cli"));
    daemonLog = fixture.resolve("daemon.log");
    ProcessBuilder daemonBuilder =
        new ProcessBuilder(
            binary.toString(),
            "daemon",
            "start",
            host.card().getFileName().toString(),
            "--card-root",
            host.card().getParent().toString(),
            "--runtime-dir",
            host.distribution().toAbsolutePath().toString());
    daemonBuilder.directory(fixture.toFile());
    daemonBuilder.redirectErrorStream(true).redirectOutput(daemonLog.toFile());
    daemonBuilder.environment().put("HOME", home.toString());
    daemonBuilder.environment().put("USERPROFILE", home.toString());
    daemonBuilder.environment().remove("GODEBUG");
    daemon = daemonBuilder.start();
    awaitReady(host.environmentId());
    EnvironmentId environment = EnvironmentId.parse(host.environmentId());
    assertTrue(daemonServer.connectionIdentity(environment).isPresent());
    assertTrue(
        secondContext
            .getBean(EnvironmentDaemonServer.class)
            .connectionIdentity(environment)
            .isEmpty(),
        "the second node must not have a local Daemon session");
  }

  private static SkillSource.Candidate skill(
      String path, String name, String description, Map<String, String> files) throws IOException {
    var output = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(output)) {
      zip.putNextEntry(new ZipEntry("SKILL.md"));
      zip.write(skillMarkdown(name, description).getBytes(StandardCharsets.UTF_8));
      for (var file : new TreeMap<>(files).entrySet()) {
        var entry = new ZipEntry(file.getKey());
        if (file.getKey().endsWith(".sh")) {
          entry.setComment("x");
        }
        zip.putNextEntry(entry);
        zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
      }
    }
    return new SkillSource.Candidate(path, name, description, output.toByteArray());
  }

  private static String skillMarkdown(String name, String description) {
    return "---\nname: " + name + "\ndescription: " + description + "\n---\nInstructions\n";
  }

  private static String previewBody(String repositoryId) {
    var body = JSON.createObjectNode();
    return repositoryId == null
        ? body.put("repository", SKILL_REPOSITORY).toString()
        : body.put("repositoryId", repositoryId).toString();
  }

  /** Confirms a preview exactly as the browser does, for a new or an existing repository. */
  private static String saveBody(JsonNode preview, List<String> paths) {
    var body = JSON.createObjectNode();
    if (preview.path("repositoryId").isString()) {
      body.set("repositoryId", preview.get("repositoryId"));
      body.set("expectedVersion", preview.required("version"));
    }
    body.set("repository", preview.required("repository"));
    body.set("branch", preview.required("branch"));
    body.set("commitId", preview.required("commitId"));
    body.set("selectedPaths", JSON.valueToTree(paths));
    return body.toString();
  }

  private static String skillId(JsonNode repository, String path) {
    return repository
        .required("skills")
        .valueStream()
        .filter(skill -> path.equals(skill.required("path").asString()))
        .findFirst()
        .orElseThrow()
        .required("id")
        .asString();
  }

  private ObjectNode agentProperties(List<String> skillIds) {
    var body =
        JSON.createObjectNode()
            .put("driver", "builtin")
            .put(
                "defaultModelId",
                jdbc.queryForObject(
                    "select default_model_id::text from agent where name='default-assistant'",
                    String.class))
            .put("variant", "default")
            .put("useProjectSkills", true)
            .put("allowDelegation", false);
    body.set("tools", JSON.valueToTree(List.of("read")));
    body.set("skillIds", JSON.valueToTree(skillIds));
    body.set("subagentIds", JSON.createArrayNode());
    body.set("launchArgs", JSON.createArrayNode());
    return body;
  }

  private String skillAgent(String name, List<String> skillIds) {
    return agentProperties(skillIds).put("name", name).toString();
  }

  /** A Local Agent on the guest's own host selects a skill without needing a model. */
  private static String guestAgent(String environmentId, String skillId) {
    var body =
        JSON.createObjectNode()
            .put("name", "guest-agent")
            .put("driver", "local")
            .put("environmentId", environmentId)
            .put("runtime", "claude")
            .put("useProjectSkills", false)
            .put("allowDelegation", false);
    body.set("tools", JSON.createArrayNode());
    body.set("skillIds", JSON.valueToTree(List.of(skillId)));
    body.set("subagentIds", JSON.createArrayNode());
    body.set("launchArgs", JSON.createArrayNode());
    return body.toString();
  }

  private JsonNode updateSelection(URI origin, JsonNode agent, List<String> skillIds)
      throws Exception {
    var body = agentProperties(skillIds);
    body.set("expectedVersion", agent.required("version"));
    return send(
        client(origin),
        request(origin, AGENTS + "/" + agent.required("id").asString())
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body.toString())),
        200);
  }

  private void runTurn(URI origin, String path, Long session, Long agentId) throws Exception {
    int ended = turnEnds(session);
    post(origin, path + "/turns", turnBody(head(client(origin), origin, path), agentId), 200);
    awaitTurnEnd(session, ended + 1);
  }

  private String skillsPrompt(Long session) {
    return jdbc.queryForObject(
        "select payload #>> '{sections,4-skills}' from harness_entry where session_id=? and kind='SYSTEM' order by sequence desc limit 1",
        String.class,
        session);
  }

  private Map<String, String> installedSkills(URI origin, DaemonHost host) throws Exception {
    return digests(
        send(client(origin), request(origin, host.path("/installed-skills")).GET(), 200));
  }

  private static Map<String, String> digests(JsonNode installed) {
    return installed
        .valueStream()
        .collect(
            Collectors.toMap(
                skill -> skill.required("id").asString(),
                skill -> skill.required("sha256").asString()));
  }

  private void awaitInstalled(URI origin, DaemonHost host, Map<String, String> expected)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    Map<String, String> actual = installedSkills(origin, host);
    while (!expected.equals(actual) && System.nanoTime() < deadline) {
      Thread.sleep(50);
      actual = installedSkills(origin, host);
    }
    assertEquals(expected, actual, this::readLog);
  }

  private static Set<String> skillDirectories(Path skills) throws IOException {
    try (var entries = Files.list(skills)) {
      return entries.map(entry -> entry.getFileName().toString()).collect(Collectors.toSet());
    }
  }

  /** Cleanup runs after the request that caused it returns. */
  private void awaitSkillDirectories(Path skills, Set<String> expected) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!expected.equals(skillDirectories(skills)) && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(expected, skillDirectories(skills), this::readLog);
  }

  private static Map<String, String> fileTree(Path root) throws IOException {
    var files = new TreeMap<String, String>();
    try (var paths = Files.walk(root)) {
      for (Path path : paths.toList()) {
        files.put(
            root.relativize(path).toString(),
            Files.isDirectory(path) ? "directory" : Files.readString(path));
      }
    }
    return files;
  }

  private HttpClient client(URI origin) {
    return "https".equals(origin.getScheme()) ? secondClient : ownerClient();
  }

  private String adminToken() {
    String cookie = adminCookieHeader();
    return cookie.substring(cookie.indexOf('=') + 1);
  }

  private JsonNode post(URI origin, String path, String body, int status) throws Exception {
    var response = exchange(origin, adminToken(), "POST", path, body);
    assertEquals(status, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  /**
   * Sends one request as the account behind {@code token}, or without a session when it is null.
   */
  private HttpResponse<String> exchange(
      URI origin, String token, String method, String path, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(origin.resolve(path))
            .timeout(Duration.ofSeconds(30))
            .header("Origin", origin.toString())
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .method(
                method,
                body.isEmpty()
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (!body.isEmpty()) {
      builder.header("Content-Type", "application/json");
    }
    if (token != null) {
      String name =
          "https".equals(origin.getScheme())
              ? StudioBrowserSession.SECURE_COOKIE
              : StudioBrowserSession.COOKIE;
      builder.header("Cookie", name + "=" + token);
    }
    return client(origin).send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private void startSecondNode(@Nullable CheckoutRecoveryProbe probe) throws Exception {
    var application =
        new SpringApplication(
            WebTestApplication.class, GatewayConfiguration.class, SharedBackends.class);
    if (probe != null) {
      application.addInitializers(ctx -> ctx.getBeanFactory().addBeanPostProcessor(probe));
    }
    secondContext =
        application.run(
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
            "--spring.ssl.bundle.jks.host-preparation-test.truststore.location=file:" + TRUST_STORE,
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
    return ownerHttpClient;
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
              Long.valueOf(environment),
              EnvironmentCapabilityIds.HOST_DIRECTORIES.value()))) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("Daemon did not reach READY: " + readLog());
  }

  private String hostRules(Long session) throws Exception {
    return jdbc.queryForObject(
        "select payload #>> '{sections,6-host-rules}' from harness_entry where session_id=? and kind='SYSTEM' order by sequence desc limit 1",
        String.class,
        session);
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

  private Long localRunIdOrNull(String turn) {
    return jdbc
        .query(
            """
            select x.execution_id from harness_execution_exit x
            join harness_entry e on e.id = x.turn_start_entry_id
            where x.kind = 'LOCAL_EXECUTION' and e.payload ->> 'identity' = ?
            order by x.created_at desc limit 1
            """,
            (rs, row) -> rs.getObject(1, Long.class),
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
            where x.kind = 'LOCAL_EXECUTION' and e.payload ->> 'identity' = ?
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
    Long runId = localRunIdOrNull(turn);
    return runId == null
        ? ""
        : LocalRunOutcomes.find(jdbc, runId).map(LocalRunOutcomes::status).orElse("");
  }

  private String localExitState(String turn) {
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
    Long runId = localRunIdOrNull(turn);
    if (runId == null) {
      return false;
    }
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

  private boolean localIdleBound(String turn) {
    Long runId = localRunIdOrNull(turn);
    if (runId == null) {
      return false;
    }
    Long end = LocalRunOutcomes.find(jdbc, runId).map(LocalRunOutcomes::endEntryId).orElse(null);
    if (end == null) {
      return false;
    }
    Long head =
        jdbc
            .query(
                """
                select b.last_head_entry_id from local_thread_binding b
                join harness_execution_exit x on x.thread_id = b.thread_id
                where x.execution_id = ? and b.native_session_id is not null
                """,
                (rs, row) -> rs.getObject(1, Long.class),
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
        where x.kind = 'LOCAL_EXECUTION' and e.payload ->> 'identity' = ?
        order by x.created_at desc limit 1
        """,
        String.class,
        turn);
  }

  private List<String> nativeTurnEntries(String turn) {
    Long runId = localRunId(turn);
    return jdbc.queryForList(
        """
        select e.kind from harness_execution_exit x
          join harness_entry start_entry on start_entry.id = x.turn_start_entry_id
          join harness_entry end_entry on end_entry.id = ?
          join harness_entry e on e.session_id = start_entry.session_id
            and e.sequence > start_entry.sequence and e.sequence < end_entry.sequence
        where x.execution_id = ? order by e.sequence
        """,
        String.class,
        LocalRunOutcomes.find(jdbc, runId).orElseThrow().endEntryId(),
        runId);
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

  private String startLocalTurn(HttpClient client, URI origin, String path, Long agentId)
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
        .required("controlId")
        .asString();
  }

  /**
   * Starts a Local turn through B while A's runtime probe is held open on the Daemon. While the
   * request waits on host I/O, each node may keep only its LISTEN connections checked out: A's
   * Daemon control reader needs the rest of the pool for heartbeats queued ahead of the probe
   * reply, so a connection kept across the probe stalls the reply until the probe times out.
   */
  private String startLocalTurnWithHeldProbe(
      HttpClient client, URI origin, String path, Long agentId, Path bridge) throws Exception {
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
      return JSON.readTree(started.body()).required("controlId").asString();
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
        .required("controlId")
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

  private String turnBody(String head, Long agentId) {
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

  private WorkClaim awaitScheduleClaim(ChatSpaceScheduleDispatcher schedules) throws Exception {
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

  private void awaitTurnEnd(Long session) throws Exception {
    awaitTurnEnd(session, 1);
  }

  private void awaitTurnEnd(Long session, int expected) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    while (System.nanoTime() < deadline) {
      if (turnEnds(session) >= expected) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("Builtin turn did not end");
  }

  private int turnEnds(Long session) {
    return jdbc.queryForObject(
        "select count(*) from harness_entry where session_id=? and kind='TURN_END'",
        Integer.class,
        session);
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

  /**
   * Gives both nodes one object store and one upstream. Replacing the finished beans also covers
   * test configurations that B, started outside the test framework, finds by component scan.
   */
  static class SharedBackends implements BeanPostProcessor {
    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
      if (bean instanceof S3StorageService) {
        return STORAGE;
      }
      return bean instanceof SkillSource ? UPSTREAM : bean;
    }
  }

  private record CompletedCheckout(HostWorkspace.Target target, HostWorkspace.Checkout checkout) {}

  /**
   * Injects a lost reply after the real remote write, or records the peer's real read-only proof.
   */
  private static final class CheckoutRecoveryProbe implements BeanPostProcessor {
    private final boolean loseReply;
    private final AtomicReference<CompletedCheckout> written = new AtomicReference<>();
    private final AtomicReference<HostWorkspace.Status> inspected = new AtomicReference<>();
    private HostWorkspace workspace;

    private CheckoutRecoveryProbe(boolean loseReply) {
      this.loseReply = loseReply;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
      if (!(bean instanceof HostWorkspace real)) {
        return bean;
      }
      assertNull(workspace, "expected one HostWorkspace routing bean");
      workspace = mock(HostWorkspace.class, delegatesTo(real));
      if (loseReply) {
        doAnswer(
                call -> {
                  HostWorkspace.Target target = call.getArgument(0);
                  var checkout = real.prepare(target);
                  assertTrue(written.compareAndSet(null, new CompletedCheckout(target, checkout)));
                  throw EnvironmentHostQueries.unavailable(
                      "Simulated lost Daemon reply after PREPARE");
                })
            .when(workspace)
            .prepare(any());
        doThrow(EnvironmentHostQueries.unavailable("Simulated outage during immediate INSPECT"))
            .when(workspace)
            .inspect(any());
      } else {
        doAnswer(
                call -> {
                  var status = real.inspect(call.getArgument(0));
                  assertTrue(inspected.compareAndSet(null, status));
                  return status;
                })
            .when(workspace)
            .inspect(any());
      }
      return workspace;
    }
  }

  /** In-memory Git host; the production source would clone over the network. */
  private static final class UpstreamRepositories implements SkillSource {
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    void publish(String repository, String commit, Candidate... skills) {
      snapshots.put(repository, new Snapshot(repository, "main", commit, List.of(skills)));
    }

    String digest(String repository, String path) {
      return snapshots.get(repository).skills().stream()
          .filter(skill -> skill.path().equals(path))
          .map(skill -> Sha256.hex(skill.archive()))
          .findFirst()
          .orElseThrow();
    }

    @Override
    public Snapshot read(String repository, String branch, String token) {
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
      return Objects.requireNonNull(snapshots.get(repository), repository);
    }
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
    private final AtomicInteger runs = new AtomicInteger();

    @Bean
    @Primary
    SingleModelGateway hostRoutingModel() {
      return SingleModelGateway.of(
          execution ->
              new ModelGateway.Admitted() {
                @Override
                public ModelGateway.Outcome run(ModelGateway.Sink sink) {
                  runs.incrementAndGet();
                  return new ModelGateway.Succeeded(
                      new ProviderCompletion(
                          new ProviderResponse(
                              "cross-node builtin response",
                              null,
                              List.of(),
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L),
                              null,
                              null)));
                }

                @Override
                public void close() {}
              });
    }
  }
}
