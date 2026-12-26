package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.stubbing.Answer;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent.ModelDelta;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent.TextDelta;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeEventSource;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;
import fun.fengwk.kkstudio.web.environment.FakeLanguageServer;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;
import fun.fengwk.kkstudio.web.storage.StorageUploadTestSupport;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Real Studio HTTP/Work/PostgreSQL and packaged-layout Go daemon; only the native CLI is fake. */
@Import({
  LocalTurnProductionChainTest.FakeModelConfiguration.class,
  LocalTurnProductionChainTest.HookConfiguration.class,
  WebStorageS3TestConfiguration.class
})
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "KK_LOCALAGENT_PRODUCTION_TEST", matches = "1")
// Each test starts and stops the Harness dispatcher, which cannot restart within one context.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LocalTurnProductionChainTest extends WebPostgresTestSupport {
  /** Optional private directory for preserving daemon logs and READY metadata. */
  private static final String RECORDS_DIR_PROPERTY = "kk-studio.it.local-turn.records-dir";

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HarnessStore store;
  @Autowired private HarnessWorkDispatcher workers;
  @Autowired private RealtimeEventSource realtime;
  @Autowired private StudioNoiseKeys noise;
  @Autowired private ObjectMapper json;
  @Autowired private StudioAccountService accounts;
  @Autowired private PostCommitDispatcher postCommitDispatcher;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private EnvironmentService environments;
  @Autowired private AgentService agents;
  @Autowired private ExecutionTempPublisher tempPublisher;
  @Autowired private StorageUploadService storageUploadService;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private SessionBlobRefManager sessionBlobRefs;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private RelayConnections relayConnections;
  @Autowired private CopyRelayHooks hooks;
  private final HttpClient http = HttpClient.newHttpClient();

  @TestConfiguration(proxyBeanMethods = false)
  static class HookConfiguration {
    @Bean
    static CopyRelayHooks copyRelayHooks() {
      return new CopyRelayHooks();
    }
  }

  private record CopyRelay(UUID source, UUID target, Answer<MuxStream> open) {}

  static final class CopyRelayHooks implements BeanPostProcessor {
    private final AtomicReference<CopyRelay> copy = new AtomicReference<>();
    private RelayConnections connections;

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof RelayConnections real) {
        connections =
            mock(
                RelayConnections.class,
                withSettings()
                    .spiedInstance(real)
                    .defaultAnswer(
                        call -> {
                          var fixture = copy.get();
                          if (fixture != null) {
                            switch (call.getMethod().getName()) {
                              case "openRelay" -> {
                                if (StackWalker.getInstance()
                                    .walk(
                                        frames ->
                                            frames.anyMatch(
                                                frame ->
                                                    frame
                                                        .getClassName()
                                                        .equals(SkillRelay.class.getName())))) {
                                  return call.callRealMethod();
                                }
                                return fixture.open().answer(call);
                              }
                              case "signal" -> {
                                Daemon daemon = call.getArgument(0);
                                if (fixture.source().equals(daemon.environmentId())
                                    || fixture.target().equals(daemon.environmentId())) {
                                  return false;
                                }
                              }
                              default -> {}
                            }
                          }
                          return call.callRealMethod();
                        }));
        return connections;
      }
      return bean;
    }
  }

  @AfterEach
  void disarmHooks() {
    hooks.copy.set(null);
  }

  // Production routes remain live while their Local sessions and delegated COPYs are exercised.
  @Test
  void resumesHandsOffAndCompactsThroughProductionRoutes(@TempDir Path files) throws Exception {
    try (var link = new DaemonReceiptFaultLink(port)) {
      runProductionChain(files, link);
    }
  }

  @Test
  void reconcilesNativeCrashWithoutReplayingStart(@TempDir Path files) throws Exception {
    var fixture = registerLocalFixture("crash-fixture");
    Path cwd = Files.createDirectory(files.resolve("work"));
    var root = place(fixture.actor(), fixture.environment(), cwd);
    String thread = "/api/harness/threads/" + root.thread();
    Path log = daemonLog(recordsDir(files), fixture.environment());
    Path starts = Files.createFile(cwd.resolve("fixture-starts"));
    Path hold = Files.createFile(cwd.resolve("fixture-hold-exit"));
    try (var link = new DaemonReceiptFaultLink(port)) {
      Process daemon =
          launchDaemon(
              repositoryRoot(), files, fixture.environment(), fixture.token(), log, link.origin());
      try {
        awaitReady(daemon, fixture.environment(), log);
        workers.start();
        String failed = startAtHead(thread, fixture.agent());
        question(root.thread(), failed);
        UUID run = localRunId(failed);
        String original = activeNativeSession(failed);
        assertNotNull(original);
        link.holdDaemonReplies();
        Files.createFile(cwd.resolve("fixture-crash"));
        await(
            () -> Files.exists(cwd.resolve("fixture-exit-held")) ? true : null,
            "native crash and bridge shutdown");
        assertFalse(Files.exists(cwd.resolve("fixture-crash")));
        link.disconnect();
        assertEquals(
            "FAILED",
            await(
                () -> activeLocalRowField(failed, "terminal_status"),
                "logical end after reconnect"));
        assertEquals(
            "FAILED",
            jdbc.queryForObject(
                "select payload ->> 'outcome' from harness_entry where id = ?",
                String.class,
                localTurnEnd(failed)));
        assertEquals("UNCONFIRMED", exitState(run));
        assertEquals(
            1,
            jdbc.queryForObject(
                "select count(*) from durable_work where target_kind = 'LOCAL_TURN' and target_id = ?",
                Integer.class,
                run));
        Files.delete(hold);
        await(
            () -> "REMOTE_ACKNOWLEDGED".equals(exitState(run)) && localCleaned(run) ? true : null,
            "physical exit after crash");
        assertNoPendingQuestion(root.thread(), failed);

        String fresh = startAtHead(thread, fixture.agent());
        answerAndWait(thread, fresh, question(root.thread(), fresh));
        String replacement = boundNativeSession(fresh);
        assertNotEquals(original, replacement);
        String resumed = startAtHead(thread, fixture.agent());
        answerAndWait(thread, resumed, question(root.thread(), resumed));
        assertEquals(replacement, boundNativeSession(resumed));
        assertEquals(List.of("fresh", "fresh", replacement), Files.readAllLines(starts));
        assertEquals(
            List.of(original, replacement, replacement),
            Files.readAllLines(cwd.resolve("fixture-inputs")));
        assertEquals(
            List.of(replacement), Files.readAllLines(cwd.resolve("fixture-resume-attempts")));
      } finally {
        Files.deleteIfExists(hold);
        workers.stop();
        stopDaemon(daemon);
      }
    }
  }

  @Test
  void queuesOnlySteersRejectedBeforeDelivery(@TempDir Path files) throws Exception {
    var fixture = registerLocalFixture("steer-queue-fixture");
    Path log = daemonLog(recordsDir(files), fixture.environment());
    Process daemon =
        launchDaemon(
            repositoryRoot(), files, fixture.environment(), fixture.token(), log, origin());
    try {
      awaitReady(daemon, fixture.environment(), log);
      assertEnvironmentDiscovery(fixture.environment());
      workers.start();
      assertRejectedSteerQueues(files, fixture.actor(), fixture.environment(), fixture.agent());
    } finally {
      workers.stop();
      stopDaemon(daemon);
    }
  }

  // A Local Agent reaches the same language servers through kk-cli in its own process tree.
  @Test
  void localTurnQueriesTheConfiguredLanguageServer(@TempDir Path files) throws Exception {
    Path workdir = Files.createDirectory(files.resolve("work"));
    Path source = Files.writeString(workdir.resolve("Sample.java"), "class Sample {}\n");
    var languageServer = new FakeLanguageServer(files, localAgentTestNode());
    var fixture = registerLocalFixture("lsp-fixture");
    UUID environment = fixture.environment();
    jdbc.update(
        "update environment set config = cast(? as jsonb) where id = ?",
        json.writeValueAsString(languageServer.daemonConfig()),
        environment);
    Path log = daemonLog(recordsDir(files), environment);
    Process daemon =
        launchDaemon(repositoryRoot(), files, environment, fixture.token(), log, origin());
    try {
      awaitReady(daemon, environment, log);
      await(
          () ->
              jdbc.queryForList(
                          "select 1 from environment_connection where environment_id = ? and enabled_capabilities @> '[\"lsp\"]'",
                          Integer.class,
                          environment)
                      .isEmpty()
                  ? null
                  : Boolean.TRUE,
          "lsp capability");
      workers.start();
      Root root = place(fixture.actor(), environment, workdir);
      String turn = startAtHead("/api/harness/threads/" + root.thread(), fixture.agent());
      question(root.thread(), turn);

      CliResult result =
          runAuthorizedCli(
              files.resolve("distribution/kk-cli"),
              workdir,
              workdir.resolve("fixture-cli-auth-" + activeNativeSession(turn) + ".json"),
              "lsp",
              "goto-definition",
              "Sample.java",
              "1");

      assertEquals(new CliResult(0, source.toRealPath() + ":1:1\n"), result);
      assertEquals(List.of("0:0"), languageServer.queries());
    } finally {
      workers.stop();
      stopDaemon(daemon);
    }
  }

  /** HTTP discovery must probe the runtimes installed on this card's host. */
  private void assertEnvironmentDiscovery(UUID environment) throws Exception {
    var runtimes =
        request("/api/platform/environments/" + environment + "/local-runtimes", null, null, 200);
    assertTrue(
        runtimes
            .valueStream()
            .anyMatch(
                item ->
                    "claude".equals(item.required("runtime").asString())
                        && item.required("installed").asBoolean()
                        && item.required("supported").asBoolean()));
  }

  private record LocalFixture(UUID environment, UUID actor, String token, String agent) {}

  private LocalFixture registerLocalFixture(String name) throws Exception {
    UUID environment = UUID.randomUUID();
    UUID actor =
        jdbc.queryForObject(
            "select id from studio_user where username = ?",
            UUID.class,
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
        {"name":"%s","driver":"local","environmentId":"%s","runtime":"claude","nativeAgent":"fixture-profile","tools":[],"skillIds":[],"useProjectSkills":false,"subagentIds":[],"launchArgs":[]}
        """
                    .formatted(name, environment),
                null,
                201)
            .required("id")
            .asString();
    return new LocalFixture(environment, actor, token, agent);
  }

  private void runProductionChain(Path files, DaemonReceiptFaultLink link) throws Exception {
    Path repo = repositoryRoot();
    Path cwd = Files.createDirectory(files.resolve("work"));
    var fixture = registerLocalFixture("local-fixture");
    UUID environment = fixture.environment();
    UUID actor = fixture.actor();
    String agent = fixture.agent();
    var root = place(actor, environment, cwd);
    String thread = "/api/harness/threads/" + root.thread();
    Path recordsDir = recordsDir(files);
    Path log = daemonLog(recordsDir, environment);
    Process daemon = launchDaemon(repo, files, environment, fixture.token(), log, link.origin());
    Process secondaryDaemon = null;
    Process publicationDaemon = null;
    var liveOutput = new CompletableFuture<ModelDelta>();
    try (var noticeConnection = jdbc.getDataSource().getConnection();
        var subscription =
            realtime.subscribe(
                root.thread(),
                event -> {
                  if (event instanceof ModelDelta delta && delta.delta() instanceof TextDelta) {
                    liveOutput.complete(delta);
                  }
                },
                () -> {})) {
      UUID remoteOwner =
          accounts
              .create(
                  "copy-" + UUID.randomUUID().toString().substring(0, 20),
                  UUID.randomUUID().toString(),
                  StudioRole.USER)
              .id();
      chatSpaces.putMember(actor, root.space(), remoteOwner, Role.MEMBER);
      UUID secondaryEnvironment = UUID.randomUUID();
      UUID publicationEnvironment = UUID.randomUUID();
      String secondaryToken = RegistrationTokens.generate();
      String publicationToken = RegistrationTokens.generate();
      jdbc.update(
          """
          insert into environment(id,owner_user_id,name,config,registration_token_hash)
          values (?,?,'Local secondary fixture','{}'::jsonb,?),
                 (?,?,'Local publication fixture','{}'::jsonb,?)
          """,
          secondaryEnvironment,
          remoteOwner,
          RegistrationTokens.hash(secondaryToken),
          publicationEnvironment,
          remoteOwner,
          RegistrationTokens.hash(publicationToken));
      chatSpaceShares.share(remoteOwner, root.space(), AssetKind.ENVIRONMENT, secondaryEnvironment);
      chatSpaceShares.share(
          remoteOwner, root.space(), AssetKind.ENVIRONMENT, publicationEnvironment);
      Path secondaryCwd = Files.createDirectory(files.resolve("secondary-work"));
      Path publicationCwd = Files.createDirectory(files.resolve("publication-work"));
      Path secondaryLog = daemonLog(recordsDir, secondaryEnvironment);
      Process launchedSecondaryDaemon =
          launchDaemonInDistribution(
              files,
              files.resolve("distribution"),
              secondaryEnvironment,
              secondaryToken,
              secondaryLog,
              "secondary-home",
              origin());
      secondaryDaemon = launchedSecondaryDaemon;
      Path publicationLog = daemonLog(recordsDir, publicationEnvironment);
      Process launchedPublicationDaemon =
          launchDaemonInDistribution(
              files,
              files.resolve("distribution"),
              publicationEnvironment,
              publicationToken,
              publicationLog,
              "publication-home",
              origin());
      publicationDaemon = launchedPublicationDaemon;
      Files.writeString(cwd.resolve("fixture-copy-source.txt"), "copied from local turn\n");
      Files.writeString(
          cwd.resolve("fixture-cli-operations.json"),
          json.writeValueAsString(
              Map.of(
                  "sourceEnvironment", environment.toString(),
                  "targetEnvironment", secondaryEnvironment.toString(),
                  "targetWorkdir", secondaryCwd.toString(),
                  "sourceFile", cwd.resolve("fixture-copy-source.txt").toString(),
                  "targetFile", secondaryCwd.resolve("fixture-copy-target.txt").toString())));
      awaitReady(daemon, environment, log);
      recordReadyDaemon(recordsDir, environment, daemon, log);
      await(
          () -> {
            assertTrue(
                launchedSecondaryDaemon.isAlive(),
                () -> "Secondary daemon exited; see " + secondaryLog);
            return Boolean.TRUE.equals(
                    jdbc.queryForObject(
                        """
          select exists(select 1 from environment_connection where environment_id = ? and status = 'READY')
          """,
                        Boolean.class,
                        secondaryEnvironment))
                ? Boolean.TRUE
                : null;
          },
          "secondary daemon READY");
      recordReadyDaemon(recordsDir, secondaryEnvironment, launchedSecondaryDaemon, secondaryLog);
      await(
          () -> {
            assertTrue(
                launchedPublicationDaemon.isAlive(),
                () -> "Publication daemon exited; see " + publicationLog);
            return Boolean.TRUE.equals(
                    jdbc.queryForObject(
                        "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY')",
                        Boolean.class,
                        publicationEnvironment))
                ? Boolean.TRUE
                : null;
          },
          "publication daemon READY");
      recordReadyDaemon(
          recordsDir, publicationEnvironment, launchedPublicationDaemon, publicationLog);
      Files.createFile(cwd.resolve("fixture-project-output"));
      workers.start();
      Publication startAttachment =
          publishAttachment(
              root, actor, environment, cwd, "start-note.txt", "start attachment bytes\n");
      var startResource = uploadResource("start-resource.txt", "start resource bytes\n");
      String turn =
          startAndObserveRuntimeCapabilities(
              root, thread, agent, startAttachment, startResource.uploadId());
      JsonNode question = question(root.thread(), turn);
      assertLocalCliOperations(turn, root, environment, cwd, secondaryCwd, secondaryEnvironment);
      // Check the COPY dependencies independently while the same production Local turn stays
      // active.
      chatSpaceShares.share(actor, root.space(), AssetKind.ENVIRONMENT, environment);
      var unrelated = new EnvironmentCreateDTO();
      unrelated.setName("Unrelated COPY fixture");
      unrelated.setDaemonConfig(new DaemonConfigDTO());
      UUID unrelatedEnvironment =
          UUID.fromString(environments.create(remoteOwner, unrelated).getId());
      chatSpaceShares.share(remoteOwner, root.space(), AssetKind.ENVIRONMENT, unrelatedEnvironment);
      UUID otherSpace = chatSpaces.create(remoteOwner, "unrelated-copy-space").id();
      chatSpaceShares.share(remoteOwner, otherSpace, AssetKind.ENVIRONMENT, secondaryEnvironment);
      for (var revoked : List.of(secondaryEnvironment, publicationEnvironment)) {
        assertRevokedCopy(
            turn,
            thread,
            cwd,
            secondaryCwd,
            publicationCwd,
            secondaryEnvironment,
            publicationEnvironment,
            revoked,
            () -> {
              if (revoked.equals(secondaryEnvironment)) {
                chatSpaceShares.unshare(
                    remoteOwner, root.space(), AssetKind.ENVIRONMENT, unrelatedEnvironment);
                chatSpaceShares.unshare(actor, root.space(), AssetKind.ENVIRONMENT, environment);
                chatSpaceShares.unshare(
                    remoteOwner, otherSpace, AssetKind.ENVIRONMENT, secondaryEnvironment);
              }
            },
            () ->
                chatSpaceShares.unshare(remoteOwner, root.space(), AssetKind.ENVIRONMENT, revoked));
        chatSpaceShares.share(remoteOwner, root.space(), AssetKind.ENVIRONMENT, revoked);
      }
      assertRevokedCopy(
          turn,
          thread,
          cwd,
          secondaryCwd,
          publicationCwd,
          secondaryEnvironment,
          publicationEnvironment,
          secondaryEnvironment,
          () -> {},
          () ->
              chatSpaceShares.unshare(
                  remoteOwner, root.space(), AssetKind.ENVIRONMENT, secondaryEnvironment));
      ModelDelta delta = liveOutput.get(10, TimeUnit.SECONDS);
      assertEquals(localRunId(turn), delta.modelInvocationId());
      assertEquals(new TextDelta("fixture text"), delta.delta());
      assertEquals(
          "fixture text",
          request(thread, null, null, 200)
              .required("activeAssistantOutput")
              .required("contents")
              .get(0)
              .required("text")
              .asString());
      assertEquals("2.1.330 (Claude Code)", runtimeVersion(turn));
      Publication steerAttachment =
          publishAttachment(
              root, actor, environment, cwd, "steer-note.txt", "steer attachment bytes\n");
      var steerResource = uploadResource("steer-resource.txt", "steer resource bytes\n");
      long steerSequence =
          assertSupportedSteer(
              thread, turn, cwd, steerAttachment, startResource.blobId(), steerResource);
      AnswerSubmission answer = answerAndWait(thread, turn, question);
      UUID appliedStep = applied(root, steerSequence);
      assertNotNull(appliedStep);
      assertNotEquals(localTurnStart(turn), appliedStep);
      assertEquals(
          "TURN_START",
          jdbc.queryForObject(
              "select kind from harness_entry where id=?", String.class, appliedStep));
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from harness_entry where parent_entry_id=? and kind='MESSAGE' and payload #>> '{message,contents,0,text}'='fixture steer'",
              Integer.class,
              appliedStep));
      assertLateAnswerInactive(thread, turn, answer);
      assertProjectedAssistantOutput(turn);
      assertTrue(request(thread, null, null, 200).toString().contains("fixture text"));
      String original = boundNativeSession(turn);
      assertOldHandleDenied(
          files.resolve("distribution/kk-cli"),
          cwd.resolve("fixture-cli-auth-" + original + ".json"));
      String resumed = startAtHead(thread, agent);
      answerAndWait(thread, resumed, question(root.thread(), resumed));
      assertEquals(original, boundNativeSession(resumed));

      // Keep the override-backed compaction fixture isolated from the existing reuse chain.
      Path overrideCwd = Files.createDirectory(files.resolve("override-work"));
      Root compactRoot = place(actor, environment, overrideCwd);
      String compactThread = "/api/harness/threads/" + compactRoot.thread();
      try (var listen = noticeConnection.createStatement()) {
        listen.execute("listen harness_tool_interaction");
      }
      var notices = noticeConnection.unwrap(PGConnection.class);
      String overrideTurn =
          startAtHeadWithLocalOverride(compactThread, agent, "fixture-override-model", "high");
      assertRootInteractionNotice(notices, compactRoot.thread());
      JsonNode overrideQuestion = question(compactRoot.thread(), overrideTurn);
      JsonNode deliveredOverride = localPlan(overrideTurn);
      assertEquals("UNANSWERED", overrideQuestion.required("answerStatus").asString());
      assertNull(overrideQuestion.path("answerRequestId").asString(null));
      Files.createFile(overrideCwd.resolve("fixture-reject-next-native-answer"));
      AnswerSubmission rejectedAnswer = answerSubmission(overrideQuestion);
      String answerRoute = compactThread + "/local-turns/" + localRunId(overrideTurn) + "/question";
      JsonNode rejectedAdmission = request(answerRoute, answerRequest(rejectedAnswer), null, 200);
      assertEquals("PENDING", rejectedAdmission.required("status").asString());
      JsonNode rejectionReceipt =
          await(
              () -> {
                JsonNode receipt = request(answerRoute, answerRequest(rejectedAnswer), null, 200);
                return "REJECTED".equals(receipt.path("status").asString()) ? receipt : null;
              },
              "native Local answer rejection");
      assertEquals(rejectedAnswer.requestId(), rejectionReceipt.required("requestId").asString());
      assertEquals("NATIVE_REJECTED", rejectionReceipt.required("resultCode").asString());
      assertRootInteractionNotice(notices, compactRoot.thread());
      assertQuestionStatus(
          compactRoot.thread(),
          overrideTurn,
          "REJECTED",
          rejectedAnswer.requestId(),
          adminCookieHeader());

      Files.createFile(overrideCwd.resolve("fixture-hold-next-native-answer"));
      AnswerSubmission acceptedAnswer = answerSubmission(overrideQuestion);
      assertNotEquals(rejectedAnswer.requestId(), acceptedAnswer.requestId());
      String secondCookie =
          StudioBrowserSession.COOKIE
              + "="
              + accounts
                  .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
                  .token();
      JsonNode acceptedAdmission =
          request(answerRoute, answerRequest(acceptedAnswer), null, 200, secondCookie);
      assertEquals("PENDING", acceptedAdmission.required("status").asString());
      JsonNode unknownReceipt =
          await(
              () -> {
                JsonNode receipt =
                    request(answerRoute, answerRequest(acceptedAnswer), null, 200, secondCookie);
                return "UNKNOWN".equals(receipt.path("status").asString()) ? receipt : null;
              },
              "answer outcome unknown while runtime response is held");
      assertEquals("UNKNOWN", unknownReceipt.required("status").asString());
      assertNull(unknownReceipt.path("resultCode").asString(null));
      assertQuestionStatus(
          compactRoot.thread(), overrideTurn, "UNKNOWN", acceptedAnswer.requestId(), secondCookie);
      JsonNode unknownRetry =
          request(
              answerRoute,
              answerRequest(
                  new AnswerSubmission(
                      UUID.randomUUID().toString(),
                      acceptedAnswer.questionId(),
                      acceptedAnswer.answer())),
              null,
              409,
              secondCookie);
      assertEquals("LOCAL_QUESTION_ALREADY_ANSWERED", unknownRetry.required("reason").asString());
      Path controls = overrideCwd.resolve("fixture-native-answer-control-calls");
      await(
          () -> Files.readAllLines(controls).contains("held:native-question") ? Boolean.TRUE : null,
          "native answer gated before delivery");
      assertEquals(
          List.of("rejected:native-question", "held:native-question"),
          Files.readAllLines(controls));

      // Lose the real Mux reply, but only after the Daemon durably recorded the native result.
      link.holdDaemonReplies();
      Files.createFile(overrideCwd.resolve("fixture-release-native-answer"));
      Path daemonJournal =
          files
              .resolve("home/.kk-studio/environments")
              .resolve(environment.toString())
              .resolve("local-turns")
              .resolve(localRunId(overrideTurn) + ".json");
      await(
          () -> {
            String result =
                json.readTree(Files.readString(daemonJournal))
                    .path("Requests")
                    .path(acceptedAnswer.requestId())
                    .path("Result")
                    .asString();
            return !result.isEmpty()
                    && "answered".equals(json.readTree(result).path("kind").asString())
                ? Boolean.TRUE
                : null;
          },
          "accepted native receipt recorded while Studio cannot receive it");
      assertQuestionStatus(
          compactRoot.thread(), overrideTurn, "UNKNOWN", acceptedAnswer.requestId(), secondCookie);
      link.disconnect();
      await(
          () ->
              "REMOTE_ACKNOWLEDGED".equals(exitState(overrideTurn)) && localCleaned(overrideTurn)
                  ? Boolean.TRUE
                  : null,
          "receipt-only answer and exit reconciliation after the daemon reconnects");
      assertEquals("SUCCEEDED", localTerminalStatus(overrideTurn));
      assertRootInteractionNotice(notices, compactRoot.thread());
      try (var unlisten = noticeConnection.createStatement()) {
        unlisten.execute("unlisten harness_tool_interaction");
      }
      JsonNode acceptedReceipt =
          request(answerRoute, answerRequest(acceptedAnswer), null, 409, secondCookie);
      assertEquals("LOCAL_QUESTION_NOT_ACTIVE", acceptedReceipt.required("reason").asString());
      assertLateAnswerInactive(compactThread, overrideTurn, acceptedAnswer);
      assertEquals(
          List.of("rejected:native-question", "held:native-question", "forwarded:native-question"),
          Files.readAllLines(overrideCwd.resolve("fixture-native-answer-control-calls")));
      String compressionSession = boundNativeSession(overrideTurn);
      assertNotEquals(original, compressionSession);
      JsonNode frozenOverride = localExecutionSettings(overrideTurn);
      assertEquals("fixture-override-model", frozenOverride.required("model").asString());
      assertEquals("high", frozenOverride.required("effort").asString());
      assertEquals("fixture-override-model", deliveredOverride.required("model").asString());
      assertEquals("high", deliveredOverride.required("effort").asString());

      Path nativeCompactions = overrideCwd.resolve("fixture-native-compactions");
      Map<String, Object> beforeCompaction = settledFacts(compactRoot.thread());
      Path probes = files.resolve("fixture-claude-probes");
      int probeCount = Files.readAllLines(probes).size();
      JsonNode availability = request(compactThread + "/compaction-availability", null, null, 200);
      assertTrue(availability.required("available").asBoolean());
      assertEquals(probeCount, Files.readAllLines(probes).size());
      assertEquals(beforeCompaction, persistedFacts(compactRoot.thread()));
      String compactionHead =
          request(compactThread, null, null, 200)
              .required("thread")
              .required("headEntryId")
              .asString();
      JsonNode compactionReceipt = compact(compactThread, compactionHead, adminCookieHeader(), 202);
      assertTrue(compactionReceipt.required("childThreadId").isNull());
      assertTrue(Files.readAllLines(probes).size() > probeCount, "POST must freshly probe");
      String compactTurn = compactionReceipt.required("turnId").asString();
      await(
          () ->
              "REMOTE_ACKNOWLEDGED".equals(exitState(compactTurn)) && localCleaned(compactTurn)
                  ? Boolean.TRUE
                  : null,
          "confirmed native compaction exit");
      assertEquals("SUCCEEDED", localTerminalStatus(compactTurn));
      assertEquals(compressionSession, boundNativeSession(compactTurn));
      JsonNode deliveredCompaction =
          json.readTree(Files.readString(overrideCwd.resolve("fixture-compact-plan")));
      assertEquals("fixture-override-model", deliveredCompaction.required("model").asString());
      assertEquals("high", deliveredCompaction.required("effort").asString());
      assertEquals(compressionSession, deliveredCompaction.required("nativeSessionId").asString());
      assertEquals("compact", deliveredCompaction.required("type").asString());
      JsonNode frozenCompaction = localExecutionSettings(compactTurn);
      assertEquals("fixture-override-model", frozenCompaction.required("model").asString());
      assertEquals("high", frozenCompaction.required("effort").asString());
      assertEquals(
          beforeCompaction.get("threads"),
          persistedFacts(compactRoot.thread()).get("threads"),
          "native compaction must not create a summary child thread");
      assertEquals(List.of("NATIVE_COMPACTION"), nativeTurnEntries(compactTurn));
      var dispatches = compactions(nativeCompactions);
      assertEquals(1, dispatches.size());
      JsonNode nativeCompact = json.readTree(dispatches.getFirst());
      assertEquals(compressionSession, nativeCompact.required("sessionId").asString());
      assertEquals(compressionSession, nativeCompact.required("resume").asString());
      assertEquals(
          json.readTree("[{\"type\":\"text\",\"text\":\"/compact\"}]"),
          nativeCompact.required("input"));
      Map<String, Object> afterCompaction = settledFacts(compactRoot.thread());
      JsonNode staleHead = compact(compactThread, compactionHead, adminCookieHeader(), 409);
      assertEquals("TURN_HEAD_CHANGED", staleHead.required("reason").asString());
      assertEquals(afterCompaction, persistedFacts(compactRoot.thread()));
      assertEquals(dispatches, compactions(nativeCompactions));

      String continuation = startAtHead(thread, agent);
      answerAndWait(thread, continuation, question(root.thread(), continuation));
      assertEquals(original, boundNativeSession(continuation));
      assertEquals(
          List.of(original, original, original), Files.readAllLines(cwd.resolve("fixture-inputs")));

      var member = createMember();
      share(root.space(), actor, member.id(), environment, UUID.fromString(agent));
      assertRejectedCompactionWithoutWrites(
          thread, root.thread(), "NO_RESOLVED_CONTEXT", member.cookie(), nativeCompactions);

      Files.createFile(cwd.resolve("fixture-missing-history"));
      String next = startAtHead(thread, agent);
      var fallbackQuestion = question(root.thread(), next);
      String fresh = activeNativeSession(next);
      assertNotEquals(original, fresh);
      assertEquals(
          List.of(original, original, original),
          Files.readAllLines(cwd.resolve("fixture-resume-attempts")));
      assertEquals(
          List.of(original, original, original, fresh),
          Files.readAllLines(cwd.resolve("fixture-inputs")));
      answerAndWait(thread, next, fallbackQuestion);
      Files.delete(cwd.resolve("fixture-missing-history"));
      // The shared history still names this blob, but it is no longer held by this Session.
      new TransactionTemplate(transactions)
          .executeWithoutResult(
              status -> sessionBlobRefs.releaseRef(root.session(), startResource.blobId()));
      String unheldObject = StorageObjectKeys.blobOriginal(startResource.blobId());
      String missingObject = StorageObjectKeys.blobOriginal(steerResource.blobId());
      s3Storage.deleteObject(missingObject);
      s3Storage.clearNetworkCalls();
      Files.write(
          cwd.resolve("fixture-expect-handoff"),
          List.of(startResource.blobId().toString(), steerResource.blobId().toString()));
      // Simulate a settled binding whose head no longer covers the visible history.
      assertEquals(
          1,
          jdbc.update(
              "update local_thread_binding set last_head_entry_id = ? where thread_id = ?",
              root.head(),
              root.thread()));
      assertRejectedCompactionWithoutWrites(
          thread, root.thread(), "NO_RESOLVED_CONTEXT", adminCookieHeader(), nativeCompactions);
      String otherCookie = member.cookie();
      String newActorTurn =
          start(
              thread,
              agent,
              request(thread, null, null, 200)
                  .required("thread")
                  .required("headEntryId")
                  .asString(),
              otherCookie);
      var newActorQuestion = question(root.thread(), newActorTurn, otherCookie);
      var objectReads =
          s3Storage.networkCalls().stream()
              .filter(call -> "readObject".equals(call.operation()))
              .toList();
      assertFalse(objectReads.stream().anyMatch(call -> call.key().equals(unheldObject)));
      assertTrue(objectReads.stream().anyMatch(call -> call.key().equals(missingObject)));
      assertFalse(
          objectReads.stream().anyMatch(InMemoryS3StorageService.NetworkCall::transactionActive));
      String newActorSession = activeNativeSession(newActorTurn);
      assertNotEquals(fresh, newActorSession);
      assertEquals(
          List.of(original, original, original),
          Files.readAllLines(cwd.resolve("fixture-resume-attempts")));
      assertEquals(
          List.of(original, original, original, fresh, newActorSession),
          Files.readAllLines(cwd.resolve("fixture-inputs")));
      answerAndWait(thread, newActorTurn, newActorQuestion, otherCookie);
      Files.delete(cwd.resolve("fixture-expect-handoff"));
      var builtinAgent = createBuiltinAgent(agent);
      String builtin = builtinAgent.required("id").asString();
      startAtHead(thread, builtin);
      await(
          () ->
              request(thread, null, null, 200).toString().contains("shared Local history only")
                  ? Boolean.TRUE
                  : null,
          "Builtin read only shareable Local history");

      String stopTurn = startAtHead(thread, agent);
      question(root.thread(), stopTurn);
      assertRevokedCopy(
          stopTurn,
          thread,
          cwd,
          cwd,
          publicationCwd,
          environment,
          publicationEnvironment,
          publicationEnvironment,
          () -> {},
          () ->
              chatSpaceShares.unshare(
                  remoteOwner, root.space(), AssetKind.ENVIRONMENT, publicationEnvironment));
      Path revokedHandle =
          cwd.resolve("fixture-cli-auth-" + activeNativeSession(stopTurn) + ".json");
      stop(thread, stopTurn);
      assertCancelledAndExited(stopTurn);
      assertOldHandleDenied(files.resolve("distribution/kk-cli"), revokedHandle);
      assertDelegation(actor, member, environment, cwd, builtin, agent);

      var stopParent = place(actor, environment, cwd);
      String stopRoot = "/api/harness/threads/" + stopParent.thread();
      String stopParentTurn = start(stopRoot, builtin, stopParent.head().toString());
      String stoppedChild = delegatedQuestion(stopParent).required("turnId").asString();
      stop(stopRoot, stopParentTurn);
      assertCancelledAndExited(stoppedChild);

      var revokeParent = place(actor, environment, cwd);
      start(
          "/api/harness/threads/" + revokeParent.thread(), builtin, revokeParent.head().toString());
      String revokedChild = delegatedQuestion(revokeParent).required("turnId").asString();
      Path revokedChildHandle =
          cwd.resolve("fixture-cli-auth-" + activeNativeSession(revokedChild) + ".json");
      await(
          () -> Files.exists(revokedChildHandle) ? Boolean.TRUE : null,
          "revoked Local child authorization capture");
      var update = new AgentUpdateDTO();
      update.setExpectedVersion(builtinAgent.required("version").asLong());
      update.setDriver("builtin");
      update.setDefaultModelId(UUID.fromString(builtinAgent.required("defaultModelId").asString()));
      update.setTools(List.of("task"));
      agents.updateAgent(
          actor,
          agents.listAgents(actor).stream()
              .filter(a -> a.getName().equals("builtin-fixture"))
              .findFirst()
              .orElseThrow()
              .getId(),
          update);
      assertCancelledAndExited(revokedChild);
      assertOldHandleDenied(files.resolve("distribution/kk-cli"), revokedChildHandle);
      assertNotNull(
          jdbc.queryForObject(
              "select access_revoked_at from harness_execution_exit where execution_id = ?",
              Timestamp.class,
              localRunId(revokedChild)));
      assertOpenCodeCapabilities(actor, environment, cwd, files.resolve("fixture-opencode-v1"));

      // The hint does not compare configuration; submission rejects a changed runtime setting.
      assertTrue(
          request(compactThread + "/compaction-availability", null, null, 200)
              .required("available")
              .asBoolean());
      var currentLocal =
          agents.listAgents(actor).stream()
              .filter(candidate -> "local-fixture".equals(candidate.getName()))
              .findFirst()
              .orElseThrow();
      var versionChange = new AgentUpdateDTO();
      versionChange.setExpectedVersion(currentLocal.getVersion());
      versionChange.setDriver("local");
      versionChange.setEnvironmentId(environment);
      versionChange.setRuntime("claude");
      versionChange.setNativeAgent("fixture-profile");
      versionChange.setEffort("low".equals(currentLocal.getEffort()) ? "high" : "low");
      var changedLocal = agents.updateAgent(actor, currentLocal.getId(), versionChange);
      assertRejectedCompactionWithoutWrites(
          compactThread, compactRoot.thread(), null, adminCookieHeader(), nativeCompactions);

      agents.deleteAgent(actor, changedLocal.getId(), changedLocal.getVersion());
      assertEquals(
          "EXECUTION_FORBIDDEN",
          request(compactThread + "/compaction-availability", null, null, 200)
              .required("disabledReason")
              .asString());
      String currentHead =
          request(compactThread, null, null, 200)
              .required("thread")
              .required("headEntryId")
              .asString();
      var beforeRevokedCompact = settledFacts(compactRoot.thread());
      compact(compactThread, currentHead, adminCookieHeader(), 404);
      assertEquals(beforeRevokedCompact, persistedFacts(compactRoot.thread()));
      assertEquals(dispatches, compactions(nativeCompactions));
    } finally {
      workers.stop();
      stopDaemon(daemon);
      if (publicationDaemon != null) {
        publicationDaemon.destroy();
        if (!publicationDaemon.waitFor(15, TimeUnit.SECONDS)) {
          publicationDaemon.descendants().forEach(ProcessHandle::destroyForcibly);
          assertTrue(publicationDaemon.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
        }
      }
      if (secondaryDaemon != null) {
        secondaryDaemon.destroy();
        if (!secondaryDaemon.waitFor(15, TimeUnit.SECONDS)) {
          secondaryDaemon.descendants().forEach(ProcessHandle::destroyForcibly);
          assertTrue(secondaryDaemon.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
        }
      }
    }
  }

  private void awaitReady(Process daemon, UUID environment, Path log) throws Exception {
    await(
        () -> {
          assertTrue(daemon.isAlive(), () -> "Daemon exited before READY; see " + log);
          return Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY')",
                      Boolean.class,
                      environment))
              ? Boolean.TRUE
              : null;
        },
        "READY daemon");
  }

  private static void stopDaemon(Process daemon) throws InterruptedException {
    daemon.destroy();
    if (!daemon.waitFor(15, TimeUnit.SECONDS)) {
      daemon.descendants().forEach(ProcessHandle::destroyForcibly);
      assertTrue(daemon.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
    }
  }

  private String startAndObserveRuntimeCapabilities(
      Root root, String thread, String agent, Publication attachment, UUID resource)
      throws Exception {
    try (var socket =
        MuxWebSocketTestClient.connect(
            http,
            URI.create("ws://127.0.0.1:" + port + ClientWebSocketHandler.PATH),
            adminCookieHeader(),
            origin())) {
      socket.sendText(
          """
          {"type":"subscribe","resource":{"kind":"thread","id":"%s"}}
          """
              .formatted(root.thread()));
      var initial = await(() -> nextSnapshot(socket), "initial Local WS snapshot");
      assertTrue(
          initial.path("localRuntimeCapabilities").isMissingNode(),
          "a Thread without a Local turn has no runtime capabilities yet");
      String turn =
          startWithAttachment(thread, agent, root.head().toString(), attachment, resource);
      JsonNode opened;
      try {
        opened =
            await(
                () -> {
                  var snapshot = nextSnapshot(socket);
                  return snapshot != null
                          && snapshot.path("localRuntimeCapabilities").path("steer").asBoolean()
                      ? snapshot
                      : null;
                },
                "WS capability update after the native session opened");
      } catch (AssertionError failure) {
        throw new AssertionError(
            "Capability snapshot: "
                + request(thread, null, null, 200)
                + " journal: "
                + activeLocalRowField(turn, "journal"),
            failure);
      }
      assertEquals(turn, opened.required("activeTurnId").asString());
      var capabilities = request(thread, null, null, 200).required("localRuntimeCapabilities");
      assertEquals(opened.required("localRuntimeCapabilities"), capabilities);
      assertTrue(capabilities.required("answer").asBoolean());
      assertTrue(capabilities.required("compact").asBoolean());
      assertTrue(capabilities.required("nativeAgent").asBoolean());
      return turn;
    }
  }

  private JsonNode nextSnapshot(MuxWebSocketTestClient socket) throws Exception {
    var frame = json.readTree(socket.nextText());
    return "snapshot".equals(frame.path("name").asString()) ? frame.required("data") : null;
  }

  private void awaitPostCommitBarrier() throws Exception {
    FutureTask<Void> barrier = new FutureTask<>(() -> null);
    postCommitDispatcher.submit("LocalTurnProductionChainTest barrier", barrier);
    barrier.get(5, TimeUnit.SECONDS);
  }

  private void assertRevokedCopy(
      String turn,
      String thread,
      Path cwd,
      Path sourceCwd,
      Path targetCwd,
      UUID sourceEnvironment,
      UUID targetEnvironment,
      UUID revokedEnvironment,
      Runnable unrelatedRevocation,
      Runnable endpointRevocation)
      throws Exception {
    int transferGateBytes = 64 * 1024;
    var transferPaused = new CountDownLatch(1);
    var releaseTransfer = new CountDownLatch(1);
    var outputRequested = new CountDownLatch(1);
    var observedOpens = new ConcurrentLinkedQueue<String>();
    var priorOperations = copyOperationIds(localRunId(turn));
    var operationId = new AtomicReference<UUID>();
    Answer<MuxStream> observeOpen =
        call -> {
          Daemon target = call.getArgument(0);
          observedOpens.add(target.environmentId().toString());
          MuxStream stream = (MuxStream) call.callRealMethod();
          if (targetEnvironment.equals(target.environmentId())) {
            // MuxSession owns the original stream identity, including resetting it on revoke.
            var delegate = delegatesTo(stream);
            return mock(
                MuxStream.class,
                withSettings()
                    .defaultAnswer(
                        streamCall -> {
                          switch (streamCall.getMethod().getName()) {
                            case "output" -> {
                              outputRequested.countDown();
                              return new CopyOutputGate(
                                  stream.output(),
                                  transferGateBytes,
                                  transferPaused,
                                  releaseTransfer);
                            }
                            default -> {
                              return delegate.answer(streamCall);
                            }
                          }
                        }));
          }
          return stream;
        };

    String session = activeNativeSession(turn);
    Path authorizationFile = cwd.resolve("fixture-cli-auth-" + session + ".json");
    // A large payload is gated below so the target has reserved and staged but cannot publish.
    Path stagedSource = sourceCwd.resolve("revocation-fixture-payload.bin");
    Files.write(stagedSource, new byte[2 * 1024 * 1024]);
    Path destination = targetCwd.resolve("revoked-copy-" + UUID.randomUUID() + ".bin");
    Path staged = destination.resolveSibling(destination.getFileName() + ".part");
    assertSame(hooks.connections, relayConnections);
    hooks.copy.set(new CopyRelay(sourceEnvironment, targetEnvironment, observeOpen));
    CompletableFuture<CliResult> copy =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return runAuthorizedCli(
                    cwd.resolve("../distribution/kk-cli").normalize(),
                    cwd,
                    authorizationFile,
                    "env",
                    "cp",
                    "--from",
                    sourceEnvironment.toString(),
                    "--to",
                    targetEnvironment.toString(),
                    stagedSource.toString(),
                    destination.toString());
              } catch (Exception failure) {
                throw new CompletionException(failure);
              }
            });
    try {
      if (!transferPaused.await(30, TimeUnit.SECONDS)) {
        CliResult result = copy.get(60, TimeUnit.SECONDS);
        assertTrue(
            false,
            "the real E2-to-E3 COPY did not reach E3's staged publication; CLI exit="
                + result.exitCode()
                + " output="
                + result.output()
                + " relay OPENs="
                + observedOpens
                + " target output requested="
                + (outputRequested.getCount() == 0));
      }
      await(
          () -> Files.exists(staged) && Files.size(staged) > 0 ? Boolean.TRUE : null,
          "E3 has accepted and staged COPY bytes");
      UUID id = awaitCopyOperationId(turn, priorOperations, targetEnvironment);
      operationId.set(id);
      var pending = store.readSnapshot(tx -> tx.exits().find(id).orElseThrow());
      assertEquals(ExecutionExitState.UNCONFIRMED, pending.state());
      assertNull(pending.accessRevokedAt(), "the operation is registered before unshare");
      assertEquals(
          sourceEnvironment,
          jdbc.queryForObject(
              "select copy_from_environment_id from harness_env_operation_exit where execution_id = ?",
              UUID.class,
              id));
      assertEquals(
          targetEnvironment,
          jdbc.queryForObject(
              "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
              UUID.class,
              id));

      unrelatedRevocation.run();
      awaitPostCommitBarrier();
      assertNull(
          store.readSnapshot(tx -> tx.exits().find(id).orElseThrow().accessRevokedAt()),
          "unrelated, own and other-space share removal must not revoke the COPY");
      endpointRevocation.run();
      var revoked =
          await(
              () -> {
                var fact = store.readSnapshot(tx -> tx.exits().find(id).orElseThrow());
                return fact.accessRevokedAt() == null ? null : fact;
              },
              "dependent COPY revocation marker");
      // Receipt reconciliation uses the independent control channel, not the paused relay data.
      await(
          () ->
              store.readSnapshot(tx -> tx.exits().find(id).orElseThrow().state())
                      == ExecutionExitState.REMOTE_ACKNOWLEDGED
                  ? Boolean.TRUE
                  : null,
          "E3 receipt reconciliation while COPY relay data remains paused");
      assertEquals(
          "FAILED",
          jdbc.queryForObject(
              "select outcome from harness_env_operation_exit where execution_id = ?",
              String.class,
              id),
          "E3 must report the interrupted in-flight publication while COPY data remains paused");
      assertNotNull(
          revoked.accessRevokedAt(),
          "revocation must mark the dependent COPY for " + revokedEnvironment);
      assertTrue(
          request(thread, null, null, 200)
              .required("localRuntimeCapabilities")
              .required("answer")
              .asBoolean(),
          "revoking a COPY dependency must not revoke the E1 Local turn");
      await(
          () -> Files.exists(staged) ? null : Boolean.TRUE,
          "revocation must remove E3's staged COPY before transfer resumes");
    } finally {
      releaseTransfer.countDown();
    }

    CliResult result = copy.get(60, TimeUnit.SECONDS);
    hooks.copy.set(null);
    assertNotEquals(0, result.exitCode(), "revoking a COPY dependency must prevent publication");
    assertFalse(Files.exists(destination), "the revoked COPY must not publish its destination");
    UUID id = operationId.get();
    String outcome =
        await(
            () ->
                jdbc.queryForObject(
                    "select outcome from harness_env_operation_exit where execution_id = ?",
                    String.class,
                    id),
            "the READY E3 Daemon's real COPY receipt");
    assertEquals("FAILED", outcome, "E3 must report the interrupted in-flight publication");
    assertFalse(Files.exists(staged));
    await(
        () ->
            store.readSnapshot(tx -> tx.exits().find(id).orElseThrow().state())
                    == ExecutionExitState.REMOTE_ACKNOWLEDGED
                ? Boolean.TRUE
                : null,
        "E3's COPY exit evidence reconciliation");
    assertNotNull(store.readSnapshot(tx -> tx.exits().find(id).orElseThrow().accessRevokedAt()));
    assertTrue(
        request(thread, null, null, 200)
            .required("localRuntimeCapabilities")
            .required("answer")
            .asBoolean(),
        "E1 must remain qualified after COPY-only revocation");
  }

  private Set<UUID> copyOperationIds(UUID sourceExecution) {
    return Set.copyOf(
        jdbc.query(
            "select execution_id from harness_env_operation_exit where source_execution_id = ? and kind = 'COPY'",
            (rs, rowNum) -> rs.getObject("execution_id", UUID.class),
            sourceExecution));
  }

  private UUID awaitCopyOperationId(String turn, Set<UUID> priorOperations, UUID targetEnvironment)
      throws Exception {
    return await(
        () -> {
          List<UUID> operations =
              copyOperationIds(localRunId(turn)).stream()
                  .filter(operation -> !priorOperations.contains(operation))
                  .toList();
          if (operations.isEmpty()) {
            return null;
          }
          assertEquals(1, operations.size(), "COPY must register one new operation");
          UUID operation = operations.getFirst();
          assertEquals(
              targetEnvironment,
              jdbc.queryForObject(
                  "select receipt_environment_id from harness_env_operation_exit where execution_id = ?",
                  UUID.class,
                  operation));
          return operation;
        },
        "new E2-to-E3 COPY operation");
  }

  private CliResult runAuthorizedCli(
      Path executable, Path cwd, Path authorizationFile, String... args) throws Exception {
    JsonNode authorization = json.readTree(Files.readString(authorizationFile));
    var command = new ArrayList<String>();
    command.add(executable.toString());
    command.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile());
    builder.redirectErrorStream(true);
    builder.environment().put("KK_IPC_ADDR", authorization.required("address").asString());
    builder.environment().put("KK_EXECUTION_HANDLE", authorization.required("handle").asString());
    Process process = builder.start();
    CompletableFuture<String> output =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
              } catch (IOException failure) {
                throw new CompletionException(failure);
              }
            });
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "authorized kk-cli env cp timed out");
    return new CliResult(process.exitValue(), output.get(10, TimeUnit.SECONDS));
  }

  private static final class CopyOutputGate extends FilterOutputStream {
    private final int stopAfterBytes;
    private final CountDownLatch transferPaused;
    private final CountDownLatch releaseTransfer;
    private int written;
    private boolean paused;

    private CopyOutputGate(
        OutputStream output,
        int stopAfterBytes,
        CountDownLatch transferPaused,
        CountDownLatch releaseTransfer) {
      super(output);
      this.stopAfterBytes = stopAfterBytes;
      this.transferPaused = transferPaused;
      this.releaseTransfer = releaseTransfer;
    }

    @Override
    public void write(int value) throws IOException {
      write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      int beforePause = Math.min(length, stopAfterBytes - written);
      if (beforePause > 0) {
        out.write(bytes, offset, beforePause);
        written += beforePause;
      }
      if (!paused && written == stopAfterBytes) {
        paused = true;
        transferPaused.countDown();
        try {
          if (!releaseTransfer.await(30, TimeUnit.SECONDS)) {
            throw new IOException("timed out waiting to release the staged COPY transfer");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IOException(
              "interrupted while waiting to release the staged COPY", interrupted);
        }
      }
      if (length > beforePause) {
        out.write(bytes, offset + beforePause, length - beforePause);
      }
    }
  }

  private void assertLocalCliOperations(
      String turn,
      Root root,
      UUID environment,
      Path cwd,
      Path secondaryCwd,
      UUID secondaryEnvironment)
      throws Exception {
    String session = activeNativeSession(turn);
    Path authFile = cwd.resolve("fixture-cli-auth-" + session + ".json");
    await(() -> Files.exists(authFile) ? Boolean.TRUE : null, "private CLI authorization capture");
    assertEquals(
        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        Files.getPosixFilePermissions(authFile));
    JsonNode auth = json.readTree(Files.readString(authFile));
    String handle = auth.required("handle").asString();
    assertEquals(43, handle.length());

    Path resultsFile = cwd.resolve("fixture-cli-results.json");
    await(
        () -> Files.exists(resultsFile) ? Boolean.TRUE : null, "all six in-turn kk-cli operations");
    JsonNode results = json.readTree(Files.readString(resultsFile));
    JsonNode space = json.readTree(results.required("spaceInspect").asString());
    assertEquals(root.space().toString(), space.required("space").required("id").asString());
    assertEquals(environment.toString(), space.required("environmentId").asString());
    assertEquals(cwd.toString(), space.required("cwd").asString());
    JsonNode history = json.readTree(results.required("sessionHistory").asString());
    assertEquals(root.thread().toString(), history.required("threadId").asString());
    assertTrue(
        results.required("environmentList").asString().contains(secondaryEnvironment.toString()));
    assertTrue(results.required("environmentExec").asString().contains("fixture-remote-exec"));
    assertEquals(
        "COMPLETE",
        json.readTree(results.required("environmentCopy").asString())
            .required("status")
            .asString());
    await(
        () ->
            List.of("REMOTE_ACKNOWLEDGED", "REMOTE_ACKNOWLEDGED")
                    .equals(
                        jdbc.queryForList(
                            """
                    select child.status from harness_execution_exit child
                    join harness_execution_exit source on child.parent_execution_id = source.execution_id
                    where source.execution_id = ? and source.kind = 'LOCAL_TURN' and child.kind = 'REMOTE'
                      and child.turn_start_entry_id = source.turn_start_entry_id and child.environment_id = ?
                    """,
                            String.class,
                            localRunId(turn),
                            secondaryEnvironment))
                ? Boolean.TRUE
                : null,
        "both remote execution exit receipts reconciled");
    assertTrue(results.required("pluginList").isTextual());
    assertEquals(
        "copied from local turn\n",
        Files.readString(secondaryCwd.resolve("fixture-copy-target.txt")));
    assertFalse(Files.readString(resultsFile).contains(handle));
  }

  private void assertOldHandleDenied(Path executable, Path authFile) throws Exception {
    await(() -> Files.exists(authFile) ? Boolean.TRUE : null, "captured execution authorization");
    assertEquals(
        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        Files.getPosixFilePermissions(authFile));
    JsonNode auth = json.readTree(Files.readString(authFile));
    CliResult result =
        runAuthorizedCli(
            executable,
            auth.required("address").asString(),
            auth.required("handle").asString(),
            "space",
            "inspect");
    assertNotEquals(0, result.exitCode());
    assertTrue(result.output().contains("execution handle"));
  }

  private CliResult runAuthorizedCli(Path executable, String address, String handle, String... args)
      throws Exception {
    var command = new ArrayList<String>();
    command.add(executable.toString());
    command.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(command).directory(executable.getParent().toFile());
    builder.redirectErrorStream(true);
    builder.environment().put("KK_IPC_ADDR", address);
    builder.environment().put("KK_EXECUTION_HANDLE", handle);
    Process process = builder.start();
    var output =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
              } catch (IOException failure) {
                throw new CompletionException(failure);
              }
            });
    boolean exited = process.waitFor(10, TimeUnit.SECONDS);
    if (!exited) {
      process.descendants().forEach(ProcessHandle::destroyForcibly);
      process.destroyForcibly();
      assertTrue(process.waitFor(5, TimeUnit.SECONDS), "kk-cli subprocess could not be stopped");
    }
    String text = output.get(5, TimeUnit.SECONDS);
    assertTrue(exited, "kk-cli subprocess timed out");
    return new CliResult(process.exitValue(), text);
  }

  private record CliResult(int exitCode, String output) {}

  private long assertSupportedSteer(
      String thread,
      String turn,
      Path cwd,
      Publication attachment,
      UUID startResource,
      UploadedResource resource)
      throws Exception {
    String key = UUID.randomUUID().toString();
    var accepted =
        appendWithAttachment(thread, turn, "fixture steer", attachment, resource.uploadId(), key);
    awaitSteerReceipt(turn, accepted.required("commandSequence").asLong(), "DELIVERED");
    assertEquals(
        accepted,
        appendWithAttachment(thread, turn, "fixture steer", attachment, resource.uploadId(), key));
    assertEquals(
        List.of(activeNativeSession(turn)), Files.readAllLines(cwd.resolve("fixture-steers")));
    assertEquals(
        List.of(
            "start:start-note.txt:start attachment bytes",
            "start-resource:resource-" + startResource + ":start resource bytes",
            "steer:steer-note.txt:steer attachment bytes",
            "steer-resource:resource-" + resource.blobId() + ":steer resource bytes"),
        Files.readAllLines(cwd.resolve("fixture-native-attachments")));
    assertEquals(turn, request(thread, null, null, 200).required("activeTurnId").asString());
    return accepted.required("commandSequence").asLong();
  }

  private void assertRejectedSteerQueues(Path files, UUID actor, UUID environment, String agent)
      throws Exception {
    // Only a steer definitively rejected before native delivery can become the next prompt.
    Path cwd = Files.createDirectory(files.resolve("steer-queue"));
    Path inputs = Files.createFile(cwd.resolve("fixture-steer-queue-inputs"));
    Root root = place(actor, environment, cwd);
    String thread = "/api/harness/threads/" + root.thread();
    String turn = start(thread, agent, root.head().toString());
    JsonNode question = question(root.thread(), turn);
    Path daemonJournal =
        files
            .resolve("home/.kk-studio/environments")
            .resolve(environment.toString())
            .resolve("local-turns")
            .resolve(localRunId(turn) + ".json");

    String unknownText = "fixture unknown steer";
    long unknown =
        append(thread, turn, unknownText, UUID.randomUUID().toString())
            .required("commandSequence")
            .asLong();
    awaitSteerReceipt(turn, unknown, "DELIVERY_UNKNOWN");
    assertNull(applied(root, unknown));

    // Leave room for the Server's attachment label, but not the Daemon's resolved path.
    String text = "queued steer " + "x".repeat(16 * 1024 - 64);
    Publication attachment =
        publishAttachment(root, actor, environment, cwd, "queued-note.txt", "queued bytes\n");
    long queued =
        request(
                thread + "/turns",
                """
                {"turnId":"%s","contents":[{"type":"TEXT","text":"%s"},{"type":"TEMP_ATTACHMENT","receiptId":"%s"}]}
                """
                    .formatted(turn, text, attachment.entryId()),
                UUID.randomUUID().toString(),
                200)
            .required("commandSequence")
            .asLong();
    awaitSteerReceipt(turn, queued, "QUEUED");
    assertNull(applied(root, queued));
    JsonNode daemonReceipts = json.readTree(Files.readString(daemonJournal)).required("Requests");
    assertEquals(
        "DELIVERY_UNKNOWN",
        daemonReceipts.required("steer:" + unknown).required("Error").asString());
    assertEquals(
        "INVALID_INPUT", daemonReceipts.required("steer:" + queued).required("Error").asString());

    UUID firstRun = localRunId(turn);
    answerAndWait(thread, turn, question);
    await(
        () -> !localRunId(turn).equals(firstRun) ? Boolean.TRUE : null,
        "new local run for rejected steer");
    String next = turn;
    assertEquals(turn, request(thread, null, null, 200).required("activeTurnId").asString());
    answerAndWait(thread, next, question(root.thread(), next));
    assertEquals(localTurnStart(next), applied(root, queued));
    assertEquals(
        turn,
        jdbc.queryForObject(
            "select e.payload #>> '{identity,turnId}' from harness_execution_exit x join harness_entry e on e.id=x.turn_start_entry_id where x.execution_id=?",
            String.class,
            localRunId(turn)));
    List<String> prompts = Files.readAllLines(inputs);
    assertEquals(2, prompts.size());
    String nextInput = json.readTree(prompts.getLast()).asString();
    assertTrue(nextInput.contains(text));
    assertEquals(nextInput.indexOf(text), nextInput.lastIndexOf(text));
    assertTrue(nextInput.contains("\nAttachments:\n- \"queued-note.txt\": "));
    assertFalse(nextInput.contains(unknownText));
    assertTrue(request(thread, null, null, 200).required("queuedCommands").isEmpty());
  }

  private void awaitSteerReceipt(String turn, long sequence, String expected) throws Exception {
    await(
        () ->
            expected.equals(
                    jdbc.queryForObject(
                        "select journal #>> array['steerReceipts', ?] from local_turn_execution where id = ?",
                        String.class,
                        "steer:" + sequence,
                        localRunId(turn)))
                ? Boolean.TRUE
                : null,
        expected + " receipt for steer " + sequence);
  }

  private UUID applied(Root root, long sequence) {
    return jdbc.queryForObject(
        "select applied_entry_id from harness_thread_command where thread_id = ? and sequence = ?",
        UUID.class,
        root.thread(),
        sequence);
  }

  private void assertOpenCodeCapabilities(UUID actor, UUID environment, Path cwd, Path v1)
      throws Exception {
    String agent =
        request(
                "/api/platform/agents",
                """
        {"name":"acp-fixture","driver":"local","environmentId":"%s","runtime":"opencode","tools":[],"skillIds":[],"useProjectSkills":false,"subagentIds":[],"launchArgs":[]}
        """
                    .formatted(environment),
                null,
                201)
            .required("id")
            .asString();
    var root = place(actor, environment, cwd);
    String thread = "/api/harness/threads/" + root.thread();
    String turn = start(thread, agent, root.head().toString());
    Path inputs = cwd.resolve("fixture-acp-inputs");
    await(
        () -> Files.exists(inputs) && !Files.readAllLines(inputs).isEmpty() ? Boolean.TRUE : null,
        "ACP fixture holding its first prompt");
    await(() -> activeNativeSession(turn), "opened ACP session");
    var capabilities = request(thread, null, null, 200).required("localRuntimeCapabilities");
    assertEquals("opencode", capabilities.required("runtime").asString());
    assertEquals("2.2.7", capabilities.required("version").asString());
    assertFalse(capabilities.required("steer").asBoolean());
    assertFalse(capabilities.required("answer").asBoolean());
    append(thread, turn, "queued ACP input", UUID.randomUUID().toString());
    assertEquals(1, request(thread, null, null, 200).required("queuedCommands").size());
    assertEquals(List.of("fixture input"), Files.readAllLines(inputs));
    Files.createFile(cwd.resolve("fixture-release-acp"));
    await(
        () -> Files.readAllLines(inputs).size() >= 2 ? Boolean.TRUE : null,
        "queued input sent as the next native prompt");
    assertEquals(List.of("fixture input", "queued ACP input"), Files.readAllLines(inputs));
    await(
        () ->
            request(thread, null, null, 200).path("activeTurnId").isMissingNode()
                ? Boolean.TRUE
                : null,
        "both ACP turns finished");
    await(
        () ->
            jdbc.queryForObject(
                        """
                select count(*) from harness_execution_exit e
                where e.thread_id = ? and e.kind = 'LOCAL_TURN' and e.status = 'REMOTE_ACKNOWLEDGED'
                """,
                        Long.class,
                        root.thread())
                    == 2L
                ? Boolean.TRUE
                : null,
        "both ACP scope exits confirmed");
    Path nativeCompactions = cwd.resolve("fixture-native-compactions");
    // GET only knows the V2 evidence. POST must observe V1's lack of compact support.
    assertTrue(
        request(thread + "/compaction-availability", null, null, 200)
            .required("available")
            .asBoolean());
    Files.createFile(v1);
    assertRejectedCompactionWithoutWrites(
        thread, root.thread(), null, adminCookieHeader(), nativeCompactions);

    Root unsupported = place(actor, environment, cwd);
    String unsupportedThread = "/api/harness/threads/" + unsupported.thread();
    String v1Turn = start(unsupportedThread, agent, unsupported.head().toString());
    await(
        () ->
            "REMOTE_ACKNOWLEDGED".equals(exitState(v1Turn)) && localCleaned(v1Turn)
                ? Boolean.TRUE
                : null,
        "OpenCode V1 scope exited");
    assertEquals("SUCCEEDED", localTerminalStatus(v1Turn));
    assertRejectedCompactionWithoutWrites(
        unsupportedThread,
        unsupported.thread(),
        "EXECUTION_UNSUPPORTED",
        adminCookieHeader(),
        nativeCompactions);

    Root empty = place(actor, environment, cwd);
    assertRejectedCompactionWithoutWrites(
        "/api/harness/threads/" + empty.thread(),
        empty.thread(),
        "NO_RESOLVED_CONTEXT",
        adminCookieHeader(),
        nativeCompactions);
  }

  private void assertRejectedCompactionWithoutWrites(
      String thread, UUID threadId, String disabledReason, String cookie, Path nativeCompactions)
      throws Exception {
    Map<String, Object> before = settledFacts(threadId);
    JsonNode availability = request(thread + "/compaction-availability", null, null, 200, cookie);
    assertEquals(disabledReason == null, availability.required("available").asBoolean());
    assertEquals(disabledReason, availability.required("disabledReason").asString(null));
    JsonNode snapshot = request(thread, null, null, 200, cookie);
    String expectedHead = snapshot.required("thread").required("headEntryId").asString();
    assertEquals(before, persistedFacts(threadId), "availability is read-only");
    List<String> compactDispatches = compactions(nativeCompactions);
    JsonNode rejected = compact(thread, expectedHead, cookie, 409);
    assertEquals("MANUAL_COMPACTION_UNAVAILABLE", rejected.required("reason").asString());
    assertEquals(before, persistedFacts(threadId), "rejected compaction must not persist changes");
    assertEquals(compactDispatches, compactions(nativeCompactions));
  }

  private static List<String> compactions(Path marker) throws IOException {
    return Files.exists(marker) ? Files.readAllLines(marker) : List.of();
  }

  private JsonNode append(String thread, String turn, String text, String key) throws Exception {
    return request(
        thread + "/turns",
        """
        {"turnId":"%s","contents":[{"type":"TEXT","text":"%s"}]}
        """
            .formatted(turn, text),
        key,
        200);
  }

  private JsonNode appendWithAttachment(
      String thread, String turn, String text, Publication attachment, UUID resource, String key)
      throws Exception {
    return request(
        thread + "/turns",
        """
        {"turnId":"%s","contents":[{"type":"TEXT","text":"%s"},{"type":"TEMP_ATTACHMENT","receiptId":"%s"},{"type":"ATTACHMENT","uploadId":"%s"}]}
        """
            .formatted(turn, text, attachment.entryId(), resource),
        key,
        200);
  }

  private JsonNode createBuiltinAgent(String localAgent) throws Exception {
    request(
        "/api/platform/providers",
        """
        {"name":"local-chain-model","providerType":"openai","baseUrl":"http://127.0.0.1:1/v1","credential":{"operation":"SET","value":"fixture-value"}}
        """,
        null,
        201);
    var model =
        request(
                "/api/platform/models",
                """
        {"type":"MODEL","providerName":"local-chain-model","name":"local-chain-model","modelId":"fixture",
        "config":{"limit":{"context":128000,"output":4096},"abilities":{"tools":true,"reasoning":false,"midConversationSystemMessages":false,"messageLevelEffort":false,"inputModalities":["TEXT"]},
        "pricing":null,"defaultVariant":"default","variants":[{"id":"default","promptCacheRetention":"NONE"}]}}
        """,
                null,
                201)
            .required("id")
            .asString();
    return request(
        "/api/platform/agents",
        """
        {"name":"builtin-fixture","driver":"builtin","defaultModelId":"%s","tools":["task"],"skillIds":[],"useProjectSkills":false,"subagentIds":["%s"],"launchArgs":[]}
        """
            .formatted(model, localAgent),
        null,
        201);
  }

  private void assertDelegation(
      UUID owner, Member member, UUID environment, Path cwd, String builtin, String local)
      throws Exception {
    var parent = place(owner, environment, cwd);
    share(parent.space(), owner, member.id(), environment, UUID.fromString(builtin));
    String parentThread = "/api/harness/threads/" + parent.thread();
    String head = parent.head().toString();
    requestStart(parentThread, local, head, member.cookie(), 404);
    String parentTurn = start(parentThread, builtin, head, member.cookie());
    var pending = delegatedQuestion(parent, member.cookie());
    String childThreadId = pending.required("threadId").asString();
    String childTurn = pending.required("turnId").asString();
    assertNotEquals(parent.thread().toString(), childThreadId);
    assertNotEquals(parentTurn, childTurn);
    String childThread = "/api/harness/threads/" + childThreadId;
    answerAndWait(childThread, childTurn, pending, member.cookie());
    assertFalse(boundNativeSession(childTurn).isBlank());
    await(
        () ->
            request(parentThread, null, null, 200).toString().contains("joined Local child")
                ? Boolean.TRUE
                : null,
        "Builtin consumed the Local Join result");
    assertEquals(
        1,
        jdbc.queryForObject(
            """
        select count(*) from harness_thread_join j
        join harness_execution_exit x on x.thread_id = j.child_thread_id and x.kind = 'LOCAL_TURN'
        join harness_entry e on e.id = x.turn_start_entry_id
        where j.parent_thread_id = ? and j.child_thread_id = ? and j.delivery = 'NOTIFY_PARENT'
          and j.final_answer_entry_id is not null and x.environment_id = ?
          and e.payload #>> '{identity,actorId}' = ?
          and e.payload #>> '{identity,placement,cwd}' = ?
        """,
            Integer.class,
            parent.thread(),
            UUID.fromString(childThreadId),
            environment,
            member.id().toString(),
            cwd.toString()));
  }

  private JsonNode delegatedQuestion(Root parent) throws Exception {
    return delegatedQuestion(parent, adminCookieHeader());
  }

  private JsonNode delegatedQuestion(Root parent, String cookie) throws Exception {
    return await(
        () -> {
          for (var item :
              request(
                      "/api/harness/interactions?rootThreadId=" + parent.thread(),
                      null,
                      null,
                      200,
                      cookie)
                  .required("items")) {
            if ("LOCAL_QUESTION".equals(item.path("type").asString())) {
              return item;
            }
          }
          return null;
        },
        "delegated Local question");
  }

  private void stop(String thread, String turn) throws Exception {
    var stopped =
        request(
            thread + "/stop",
            json.createObjectNode()
                .put("turnId", turn)
                .put("stopRequestId", UUID.randomUUID().toString())
                .put(
                    "expectedVersion",
                    request(thread, null, null, 200)
                        .required("thread")
                        .required("version")
                        .asString())
                .toString(),
            null,
            202);
    assertEquals("STOPPED", stopped.required("status").asString());
  }

  private void assertCancelledAndExited(String turn) throws Exception {
    UUID runId = localRunId(turn);
    await(
        () ->
            "REMOTE_ACKNOWLEDGED".equals(exitState(runId)) && localCleaned(runId)
                ? Boolean.TRUE
                : null,
        "confirmed exit after cancellation");
    assertEquals("CANCELLED", localTerminalStatus(runId));
  }

  private String startAtHead(String thread, String agent) throws Exception {
    return start(
        thread,
        agent,
        request(thread, null, null, 200).required("thread").required("headEntryId").asString());
  }

  private String startAtHeadWithLocalOverride(
      String thread, String agent, String model, String effort) throws Exception {
    String head =
        request(thread, null, null, 200).required("thread").required("headEntryId").asString();
    String body =
        """
        {"agentId":"%s","expectedHeadEntryId":"%s","modelOverride":{"type":"LOCAL","model":"%s","effort":"%s"},"contents":[{"type":"TEXT","text":"fixture input"}]}
        """
            .formatted(agent, head, model, effort);
    return request(thread + "/turns", body, UUID.randomUUID().toString(), 200)
        .required("turnId")
        .asString();
  }

  private AnswerSubmission answerAndWait(String thread, String turn, JsonNode question)
      throws Exception {
    return answerAndWait(thread, turn, question, adminCookieHeader());
  }

  private AnswerSubmission answerAndWait(
      String thread, String turn, JsonNode question, String cookie) throws Exception {
    UUID runId = localRunId(turn);
    var submission = answerSubmission(question);
    JsonNode admitted =
        request(
            thread + "/local-turns/" + runId + "/question",
            answerRequest(submission),
            null,
            200,
            cookie);
    assertEquals(submission.requestId(), admitted.required("requestId").asString());
    assertEquals(submission.questionId(), admitted.required("questionId").asString());
    assertEquals("PENDING", admitted.required("status").asString());
    assertNull(admitted.path("resultCode").asString(null));
    await(
        () ->
            "REMOTE_ACKNOWLEDGED".equals(exitState(runId)) && localCleaned(runId)
                ? Boolean.TRUE
                : null,
        "confirmed exit after answer");
    assertEquals("SUCCEEDED", localTerminalStatus(runId));
    return submission;
  }

  private AnswerSubmission answerSubmission(JsonNode question) throws Exception {
    return new AnswerSubmission(
        UUID.randomUUID().toString(),
        question.required("questionId").asString(),
        json.readTree("{\"kind\":\"answered\",\"answers\":{\"Continue?\":{\"text\":\"Yes\"}}}"));
  }

  private void assertLateAnswerInactive(String thread, String turn, AnswerSubmission accepted)
      throws Exception {
    String route = thread + "/local-turns/" + localRunId(turn) + "/question";
    JsonNode replay = request(route, answerRequest(accepted), null, 409);
    assertEquals("LOCAL_QUESTION_NOT_ACTIVE", replay.required("reason").asString());
    var conflictingAnswer =
        json.readTree("{\"kind\":\"answered\",\"answers\":{\"Continue?\":{\"text\":\"No\"}}}");
    var conflict =
        request(
            route,
            answerRequest(
                new AnswerSubmission(
                    accepted.requestId(), accepted.questionId(), conflictingAnswer)),
            null,
            409);
    assertEquals("LOCAL_QUESTION_NOT_ACTIVE", conflict.required("reason").asString());
    assertNoPendingQuestion(UUID.fromString(thread.substring(thread.lastIndexOf('/') + 1)), turn);
  }

  private static void assertRootInteractionNotice(PGConnection notices, UUID root)
      throws Exception {
    boolean found = false;
    for (var notice : notices.getNotifications(5_000)) {
      assertFalse(notice.getParameter().isBlank(), "Local Work must not resync all interactions");
      found |= root.toString().equals(notice.getParameter());
    }
    assertTrue(found, "Expected interaction change at its execution root");
  }

  private void assertQuestionStatus(
      UUID threadId, String turn, String status, String requestId, String cookie) throws Exception {
    JsonNode interaction =
        await(
            () -> {
              for (JsonNode item :
                  request(
                          "/api/harness/interactions?rootThreadId=" + threadId,
                          null,
                          null,
                          200,
                          cookie)
                      .required("items")) {
                if ("LOCAL_QUESTION".equals(item.path("type").asString())
                    && turn.equals(item.path("turnId").asString())
                    && status.equals(item.path("answerStatus").asString())
                    && requestId.equals(item.path("answerRequestId").asString())) {
                  return item;
                }
              }
              return null;
            },
            "Local question projection status " + status);
    assertEquals(requestId, interaction.required("answerRequestId").asString());
  }

  private void assertNoPendingQuestion(UUID threadId, String turn) throws Exception {
    JsonNode items =
        request("/api/harness/interactions?rootThreadId=" + threadId, null, null, 200)
            .required("items");
    boolean found = false;
    for (JsonNode item : items) {
      if ("LOCAL_QUESTION".equals(item.path("type").asString())
          && turn.equals(item.path("turnId").asString())) {
        found = true;
        break;
      }
    }
    assertFalse(found, "accepted Local answer must leave the pending interaction projection");
  }

  private String answerRequest(AnswerSubmission submission) {
    return json.createObjectNode()
        .put("requestId", submission.requestId())
        .put("questionId", submission.questionId())
        .set("answer", submission.answer())
        .toString();
  }

  private void assertProjectedAssistantOutput(String turn) throws Exception {
    UUID start = localTurnStart(turn);
    UUID end = localTurnEnd(turn);
    var payloads =
        jdbc.queryForList(
            """
        select e.payload::text from harness_entry first
        join harness_entry last on last.id = ?
        join harness_entry e on e.session_id = first.session_id
          and e.sequence > first.sequence and e.sequence < last.sequence
        where first.id = ? and e.kind = 'MESSAGE' order by e.sequence
        """,
            String.class,
            end,
            start);
    JsonNode assistant = null;
    JsonNode result = null;
    for (String text : payloads) {
      var payload = json.readTree(text);
      var message = payload.path("message");
      if (message.path("role").asString().equals("ASSISTANT")
          && message.path("contents").toString().contains("ProjectionRead")) {
        assistant = message;
      }
      if (message.path("role").asString().equals("TOOL")
          && message.path("contents").toString().contains("ProjectionRead")) {
        result = message.path("contents").get(0);
      }
      assertFalse(text.contains("BASE64_SECRET_MARKER"));
      assertFalse(text.contains("OTHER_SECRET_MARKER"));
      assertFalse(text.contains("PRIVATE_INPUT_TAIL"));
    }
    assertNotNull(assistant);
    assertNotNull(result);
    var contents = assistant.required("contents");
    assertEquals("thinking", contents.get(0).path("type").asString());
    assertEquals("R".repeat(300 * 1024), contents.get(0).path("text").asString());
    assertEquals("X".repeat(300 * 1024), contents.get(1).path("text").asString());
    var call = contents.get(2);
    assertEquals("tool_call", call.path("type").asString());
    assertEquals(call.path("toolCallId"), result.path("toolCallId"));
    assertTrue(
        call.path("argumentsJson").asString().getBytes(StandardCharsets.UTF_8).length <= 33 * 1024);
    assertTrue(
        result
                .path("contents")
                .get(0)
                .path("text")
                .asString()
                .getBytes(StandardCharsets.UTF_8)
                .length
            <= 16 * 1024);
    var details = json.readTree(result.required("detailsJson").asString());
    assertEquals(1, details.path("images").asInt());
    assertTrue(details.path("truncated").asBoolean());
  }

  private JsonNode localPlan(String turn) throws Exception {
    String plan =
        jdbc.queryForObject(
            "select plan::text from local_turn_execution where id = ?",
            String.class,
            localRunId(turn));
    return json.readTree(plan);
  }

  private JsonNode localExecutionSettings(String turn) throws Exception {
    String settings =
        jdbc.queryForObject(
            "select payload #>> '{settings,execution,settings}' from harness_entry where id = ?",
            String.class,
            localTurnStart(turn));
    return json.readTree(settings);
  }

  private String runtimeVersion(String turn) {
    return jdbc.queryForObject(
        """
        select b.preparation #>> '{local,runtimeVersion}' from local_thread_binding b
          join harness_execution_exit x on x.thread_id = b.thread_id
          join harness_entry e on e.id = x.turn_start_entry_id
        where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
        order by x.created_at desc limit 1
        """,
        String.class,
        turn);
  }

  private UploadedResource uploadResource(String filename, String text) throws Exception {
    byte[] content = text.getBytes(StandardCharsets.UTF_8);
    var uploads = new StorageUploadTestSupport(storageUploadService, s3Storage, jdbc);
    String uploadPath = "/api/platform/storage/uploads";
    String uploadId =
        request(
                uploadPath,
                """
                {"filename":"%s","mediaType":"text/plain","sizeBytes":"%d","sha256":"%s"}
                """
                    .formatted(filename, content.length, uploads.sha256Hex(content)),
                null,
                201)
            .required("id")
            .asString();
    uploads.putUploadContent(uploadId, content, "text/plain");
    UUID blobId =
        UUID.fromString(
            request(uploadPath + "/" + uploadId + "/complete", "", null, 200)
                .required("blobId")
                .asString());
    return new UploadedResource(UUID.fromString(uploadId), blobId);
  }

  private Publication publishAttachment(
      Root root, UUID actor, UUID environment, Path cwd, String filename, String text) {
    byte[] contents = text.getBytes(StandardCharsets.UTF_8);
    return tempPublisher.publish(
        new TempExecutionTarget(actor, root.space(), root.session(), environment, cwd.toString()),
        filename,
        contents);
  }

  private String startWithAttachment(
      String thread, String agent, String head, Publication attachment, UUID resource)
      throws Exception {
    return request(
            thread + "/turns",
            """
            {"agentId":"%s","expectedHeadEntryId":"%s","contents":[{"type":"TEXT","text":"fixture input"},{"type":"TEMP_ATTACHMENT","receiptId":"%s"},{"type":"ATTACHMENT","uploadId":"%s"}]}
            """
                .formatted(agent, head, attachment.entryId(), resource),
            UUID.randomUUID().toString(),
            200)
        .required("turnId")
        .asString();
  }

  private String start(String thread, String agent, String head) throws Exception {
    return start(thread, agent, head, adminCookieHeader());
  }

  private String start(String thread, String agent, String head, String cookie) throws Exception {
    return requestStart(thread, agent, head, cookie, 200).required("turnId").asString();
  }

  private JsonNode requestStart(String thread, String agent, String head, String cookie, int status)
      throws Exception {
    return request(
        thread + "/turns",
        """
        {"agentId":"%s","expectedHeadEntryId":"%s","contents":[{"type":"TEXT","text":"fixture input"}]}
        """
            .formatted(agent, head),
        UUID.randomUUID().toString(),
        status,
        cookie);
  }

  private JsonNode question(UUID thread, String turn) throws Exception {
    return question(thread, turn, adminCookieHeader());
  }

  private JsonNode question(UUID thread, String turn, String cookie) throws Exception {
    return await(
        () -> {
          for (var item :
              request("/api/harness/interactions?rootThreadId=" + thread, null, null, 200, cookie)
                  .required("items")) {
            if ("LOCAL_QUESTION".equals(item.path("type").asString())
                && turn.equals(item.path("turnId").asString())) {
              return item;
            }
          }
          return null;
        },
        "pending Local question");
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

  private String exitState(String turn) {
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

  private UUID localTurnStart(String turn) {
    return jdbc.queryForObject(
        """
        select x.turn_start_entry_id from harness_execution_exit x
        join harness_entry e on e.id = x.turn_start_entry_id
        where x.kind = 'LOCAL_TURN' and e.payload #>> '{identity,turnId}' = ?
        order by x.created_at desc limit 1
        """,
        UUID.class,
        turn);
  }

  private UUID localTurnEnd(String turn) {
    return jdbc.queryForObject(
        """
        select e.id from harness_entry e
        join harness_entry s on s.id = (e.payload ->> 'turnStartEntryId')::uuid
        where e.kind = 'TURN_END' and s.payload #>> '{identity,turnId}' = ?
        order by s.sequence desc, e.sequence desc limit 1
        """,
        UUID.class,
        turn);
  }

  private String localTerminalStatus(String turn) {
    return localTerminalStatus(localRunId(turn));
  }

  private String localTerminalStatus(UUID runId) {
    String outcome =
        jdbc.queryForObject(
            """
            select e.payload ->> 'outcome' from harness_execution_exit x
            join harness_entry start on start.id = x.turn_start_entry_id
            join harness_entry e on e.kind = 'TURN_END'
              and (e.payload ->> 'turnStartEntryId')::uuid = start.id
            where x.execution_id = ?
            order by e.sequence desc limit 1
            """,
            String.class,
            runId);
    return switch (outcome) {
      case "COMPLETED" -> "SUCCEEDED";
      case "FAILED" -> "FAILED";
      case "STOPPED", "CANCELLED" -> "CANCELLED";
      default -> throw new IllegalStateException("Unknown TurnEnd outcome " + outcome);
    };
  }

  private boolean localCleaned(String turn) {
    UUID runId = localRunIdOrNull(turn);
    return runId != null && localCleaned(runId);
  }

  private boolean localCleaned(UUID runId) {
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

  private String exitState(UUID runId) {
    return jdbc
        .query(
            "select status from harness_execution_exit where execution_id = ?",
            (rs, row) -> rs.getString(1),
            runId)
        .stream()
        .findFirst()
        .orElse("");
  }

  private String activeLocalRowField(String turn, String field) {
    return jdbc.queryForObject(
        "select to_jsonb(l) ->> ? from local_turn_execution l where id = ?",
        String.class,
        field,
        localRunId(turn));
  }

  private String activeNativeSession(String turn) {
    return jdbc.queryForObject(
        """
        select l.native_session_id from local_turn_execution l
        where l.id = ?
        """,
        String.class,
        localRunId(turn));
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

  private Root place(UUID actor, UUID environment, Path cwd) {
    UUID space = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID head = UUID.randomUUID();
    var settings =
        new BranchSettings(
            UUID.fromString("81093e33-bae6-91ab-4afa-a64599475ac4"),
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
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        """
        insert into chat_space_session(space_id,position,session_id,created_by_user_id,environment_id,cwd)
        values (?,0,?,?,?,?)
        """,
        space,
        session,
        actor,
        environment,
        cwd.toString());
    return new Root(thread, head, space, session);
  }

  private Path recordsDir(Path files) throws IOException {
    String configured = System.getProperty(RECORDS_DIR_PROPERTY);
    Path directory =
        configured == null || configured.isBlank()
            ? files
            : Path.of(configured).toAbsolutePath().normalize();
    Files.createDirectories(directory);
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    return directory;
  }

  private Path daemonLog(Path recordsDir, UUID environment) throws IOException {
    Path log = recordsDir.resolve("local-turn-daemon-" + environment + ".log");
    Files.createFile(
        log, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    return log;
  }

  private void recordReadyDaemon(Path recordsDir, UUID environment, Process daemon, Path log)
      throws IOException {
    UUID instanceId =
        jdbc.queryForObject(
            """
            select daemon_instance_id
            from environment_connection
            where environment_id = ? and status = 'READY'
            """,
            UUID.class,
            environment);
    Path metadata = recordsDir.resolve("local-turn-daemon-" + environment + ".meta");
    Files.createFile(
        metadata,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(
        metadata,
        String.join(
                System.lineSeparator(),
                List.of(
                    "environmentId=" + environment,
                    "daemonInstanceId=" + instanceId,
                    "pid=" + daemon.pid(),
                    "log=" + log.toAbsolutePath()))
            + System.lineSeparator(),
        StandardCharsets.UTF_8);
  }

  private Process launchDaemon(
      Path repo, Path files, UUID environment, String token, Path log, String daemonOrigin)
      throws Exception {
    Path distribution = Files.createDirectory(files.resolve("distribution"));
    Path bridge = Files.createDirectories(distribution.resolve("runtime/localagent"));
    // The fake native CLI echoes actual effort flags for OAR's startup readback.
    String fakeClaude =
        Files.readString(repo.resolve("environment/localagent-bridge/fake-claude.mjs"))
            .replace(
                "${'I'.repeat(1800)}PRIVATE_INPUT_TAIL",
                "${'I'.repeat(40000)}PRIVATE_INPUT_TAIL${'I'.repeat(40000)}")
            .replace(
                "if (input.includes('\\nAttachments:\\n')) {",
                "if (!existsSync('fixture-steer-queue-inputs') && input.includes('\\nAttachments:\\n')) {")
            .replace(
                "        if (resume) {\n          assert.equal(input, 'fixture input');",
                """
                        if (existsSync('fixture-steer-queue-inputs')) {
                          appendFileSync('fixture-steer-queue-inputs', `${JSON.stringify(input)}\\n`);
                        } else if (resume) {
                          assert.equal(input, 'fixture input');""");
    String replies = "const replies = {";
    assertTrue(fakeClaude.contains(replies));
    Path cli =
        Files.writeString(
            distribution.resolve("claude"),
            fakeClaude.replace(
                replies,
                """
        const effort = args.find(arg => arg.startsWith('--effort='))?.slice('--effort='.length)
          ?? (args.includes('--effort') ? args[args.indexOf('--effort') + 1] : undefined);
        const replies = {
          get_settings: { applied: { effort } },
        """));
    Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
    Files.setPosixFilePermissions(
        Files.copy(
            repo.resolve("environment/localagent-bridge/fake-opencode.mjs"),
            distribution.resolve("opencode")),
        PosixFilePermissions.fromString("rwx------"));
    Path node = localAgentTestNode();
    Files.createSymbolicLink(bridge.resolve("node"), node);
    Files.copy(
        Path.of(
            System.getProperty(
                "kk-studio.it.local-turn.bridge",
                repo.resolve("environment/localagent-bridge/dist/bridge.mjs").toString())),
        bridge.resolve("bridge-production.mjs"));
    try (var wrapper =
        LocalTurnProductionChainTest.class.getResourceAsStream(
            "/fun/fengwk/kkstudio/web/harness/local-turn-answer-rejection-bridge.mjs")) {
      if (wrapper == null) {
        throw new IllegalStateException("test Local bridge wrapper resource is missing");
      }
      Files.writeString(
          bridge.resolve("bridge.mjs"),
          new String(wrapper.readAllBytes(), StandardCharsets.UTF_8)
              .replace(
                  "  if (command.type === 'answer') {",
                  """
                    if (command.type === 'steer' && command.input === 'fixture unknown steer') {
                      process.stdout.write(`${JSON.stringify({
                        type: 'result', id: command.id, outcome: { kind: 'unknown' },
                      })}\\n`);
                      return;
                    }
                    if (command.type === 'answer') {"""));
    }
    DaemonBinary.build(repo, distribution.resolve("kk-cli"));
    return launchDaemonInDistribution(
        files, distribution, environment, token, log, "home", daemonOrigin);
  }

  private Process launchDaemonInDistribution(
      Path files,
      Path distribution,
      UUID environment,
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
    DaemonBinary.provisionCard(
        cards,
        new DaemonBinary.BoundCard(
            daemonOrigin,
            environment.toString(),
            "Local fixture",
            Base64.getEncoder().encodeToString(noise.publicKey()),
            token));
    var builder =
        new ProcessBuilder(
                distribution.resolve("kk-cli").toString(),
                "daemon",
                "start",
                environment.toString(),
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
    return builder.start();
  }

  private static Path localAgentTestNode() throws IOException {
    String configured = System.getenv("KK_LOCALAGENT_TEST_NODE");
    if (configured == null || configured.isBlank()) {
      throw new IllegalStateException("KK_LOCALAGENT_TEST_NODE must point to a Node 24 executable");
    }
    return Path.of(configured).toRealPath();
  }

  private JsonNode request(String route, String body, String key, int status) throws Exception {
    return request(route, body, key, status, adminCookieHeader());
  }

  private JsonNode request(String route, String body, String key, int status, String cookie)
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
    return json.readTree(response.body());
  }

  private JsonNode compact(String thread, String expectedHead, String cookie, int status)
      throws Exception {
    return request(
        thread + "/compact",
        json.createObjectNode().put("expectedHeadEntryId", expectedHead).toString(),
        null,
        status,
        cookie);
  }

  private Map<String, Object> settledFacts(UUID threadId) throws Exception {
    return await(
        () -> {
          var facts = persistedFacts(threadId);
          return ((Number) facts.get("work")).longValue() == 0 ? facts : null;
        },
        "settled compaction target Work");
  }

  private Map<String, Object> persistedFacts(UUID threadId) {
    return jdbc.queryForMap(
        """
        select version, head_entry_id,
          (select count(*) from harness_entry) as entries,
          (select count(*) from harness_thread) as threads,
          (select count(*) from harness_thread_join) as joins,
          (select count(*) from harness_thread_command) as commands,
          (select count(*) from local_turn_execution) as local_turns,
          (select count(*) from harness_execution_exit) as exits,
          (select count(*) from durable_work w where w.target_id = t.id or w.target_id in
             (select l.id from local_turn_execution l where l.thread_id = t.id
              union select x.execution_id from harness_execution_exit x
                where x.thread_id = t.id and x.kind = 'LOCAL_TURN')) as work
        from harness_thread t where t.id = ?
        """,
        threadId);
  }

  private List<String> nativeTurnEntries(String turn) {
    return jdbc.queryForList(
        """
        select e.kind from harness_entry start_entry
        join harness_entry end_entry on end_entry.id = ?
        join harness_entry e on e.session_id = start_entry.session_id
          and e.sequence > start_entry.sequence and e.sequence < end_entry.sequence
        where start_entry.id = ? order by e.sequence
        """,
        String.class,
        localTurnEnd(turn),
        localTurnStart(turn));
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }

  private static <T> T await(Check<T> check, String what) throws Exception {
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

  private static Path repositoryRoot() {
    for (Path path = Path.of("").toAbsolutePath(); path != null; path = path.getParent()) {
      if (Files.isRegularFile(path.resolve("environment/go.mod"))) {
        return path;
      }
    }
    throw new IllegalStateException("Repository root not found");
  }

  @FunctionalInterface
  interface Check<T> {
    T get() throws Exception;
  }

  private Member createMember() {
    String fixturePassword = UUID.randomUUID().toString();
    UUID user = accounts.create("local-fixture-member", fixturePassword, StudioRole.USER).id();
    return new Member(
        user,
        StudioBrowserSession.COOKIE
            + "="
            + accounts.login("local-fixture-member", fixturePassword).token());
  }

  private void share(UUID space, UUID owner, UUID user, UUID environment, UUID agent) {
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'MEMBER')", space, user);
    jdbc.update(
        "insert into chat_space_environment(space_id,environment_id,shared_by_user_id) values (?,?,?)",
        space,
        environment,
        owner);
    jdbc.update(
        "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (?,?,?)",
        space,
        agent,
        owner);
  }

  private record Member(UUID id, String cookie) {}

  private record AnswerSubmission(String requestId, String questionId, JsonNode answer) {}

  private record UploadedResource(UUID uploadId, UUID blobId) {}

  private record Root(UUID thread, UUID head, UUID space, UUID session) {}

  static class FakeModelConfiguration {
    @Bean
    @Primary
    SingleModelGateway localChainModel() {
      return new SingleModelGateway() {
        @Override
        public Admission admit(Execution execution) {
          var messages = execution.request().messages();
          var results =
              messages.stream()
                  .flatMap(message -> message.contents().stream())
                  .filter(ProviderToolResultBlock.class::isInstance)
                  .map(ProviderToolResultBlock.class::cast)
                  .toList();
          ProviderResponse response;
          var usage = new ModelUsage(1, 2, 0, 0, Map.of(), 0L, 3L);
          String history = messages.toString();
          if (history.contains("ProjectionRead")) {
            assertFalse(history.contains("BASE64_SECRET_MARKER"));
            assertFalse(history.contains("OTHER_SECRET_MARKER"));
            assertFalse(history.contains("PRIVATE_INPUT_TAIL"));
            assertFalse(history.contains("<handoff_context>"));
            assertFalse(results.isEmpty());
            response =
                new ProviderResponse(
                    "shared Local history only",
                    null,
                    List.of(),
                    GenerationStopReason.COMPLETE,
                    usage,
                    null,
                    null);
          } else if (history.contains("<job_result") && history.contains("kind=\"SUBAGENT\"")) {
            boolean revoked = history.contains("Access revoked");
            assertTrue(revoked || history.contains("fixture text"), history);
            response =
                new ProviderResponse(
                    revoked ? "Local child access revoked" : "joined Local child",
                    null,
                    List.of(),
                    GenerationStopReason.COMPLETE,
                    usage,
                    null,
                    null);
          } else if (results.isEmpty()) {
            response =
                new ProviderResponse(
                    null,
                    null,
                    List.of(
                        new ProviderToolCall(
                            "call-local",
                            "task",
                            "{\"title\":\"Review task\",\"subagent_type\":\"local-fixture\",\"prompt\":\"fixture input\"}")),
                    GenerationStopReason.COMPLETE,
                    usage,
                    null,
                    null);
          } else {
            assertEquals(1, results.size());
            var result = results.getFirst();
            if (result.error()) {
              assertTrue(result.contents().toString().contains("Access revoked"), result::toString);
            } else {
              assertEquals(
                  "job.started",
                  HarnessJson.STRICT_DECIMAL
                      .readTree(result.detailsJson())
                      .path("kind")
                      .asString());
            }
            response =
                new ProviderResponse(
                    result.error() ? "Local child access revoked" : "Waiting for Local child",
                    null,
                    List.of(),
                    GenerationStopReason.COMPLETE,
                    usage,
                    null,
                    null);
          }
          return new Admitted() {
            @Override
            public Outcome run(Sink sink) {
              return new Succeeded(new ProviderCompletion(response));
            }

            @Override
            public void close() {}
          };
        }
      };
    }
  }
}
