package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityFailedException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.processor.JobWaitReminders;
import fun.fengwk.kkstudio.harness.runtime.processor.ShellJobProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.studio.ChatSpaceService;
import fun.fengwk.kkstudio.studio.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;

/** 后台 shell：真实 PostgreSQL、Runtime 与全部 Processor，受控模型和环境传输。 */
@Import({
  ThreadJoinDelegationPostgresIntegrationTest.EchoModelGatewayConfiguration.class,
  BackgroundShellPostgresIntegrationTest.TransportConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class BackgroundShellPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final long AWAIT_SECONDS = 60;
  @Autowired private EchoModelGateway echoGateway;
  @Autowired private FakeTransport transport;
  @Autowired private SystemSettingsService systemSettings;
  @LocalServerPort private int port;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private EnvironmentHostQueries hostQueries;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private ShellJobProcessor shellJobProcessor;
  @Autowired private JobWaitReminders jobWaitReminders;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private AgentRuntimeReader agentSnapshots;
  @Autowired private AgentService agents;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private PlatformTransactionManager transactionManager;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID nodeInstanceId;

  private AgentRuntime frozenAgent;
  private Long parentId;
  private AgentDTO worker;
  private final List<HarnessWorkDispatcher> testDispatchers = new ArrayList<>();
  private final List<ExecutorService> testExecutors = new ArrayList<>();

  @BeforeEach
  void freezeFixtureAgent() {
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id=1 and name='default-assistant'", Long.class);
    frozenAgent = resolveAgent(agentId);
  }

  @Test
  void completionResumesTheSameExecutionAfterAnImmediateDispatch() {
    start("BG_SHELL|build --all", true);
    awaitWaiting();
    Long jobId = onlyJob();
    TurnIdentity identity = TurnControlCommands.identity(runtime, parentId);
    assertEquals(1, transport.launches());
    var jobView = runtime.getThreadSnapshot(parentId).jobs().getFirst();
    assertEquals(jobId.toString(), jobView.jobId());
    assertEquals(JobSource.KK, jobView.source());
    assertEquals("SHELL", jobView.kind().name());
    assertTrue(jobView.stoppable());
    assertNotNull(jobView.deadlineAt());
    assertNull(jobView.activity());
    int calls = echoGateway.calls();
    assertEquals("build --all", transport.arguments(jobId).path("command").asString());
    assertFalse(transport.arguments(jobId).has("background"));
    assertFalse(transport.arguments(jobId).has("title"));
    assertEquals(1800, transport.arguments(jobId).path("timeout_seconds").asInt());
    assertEquals(identity, activeIdentity(jobId).orElseThrow());
    var started =
        runtime.getThreadHistory(parentId).path().entries().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .filter(message -> message.toolResultMetadata() != null)
            .map(message -> message.message().contents().getFirst())
            .map(ToolResultMessageContent.class::cast)
            .findFirst()
            .orElseThrow();
    var details = HarnessJson.STRICT.readTree(started.detailsJson());
    assertEquals("job.started", details.path("kind").asString());
    assertEquals("SHELL", details.path("jobKind").asString());
    assertEquals(jobId.toString(), details.path("jobId").asString());
    assertEquals("build --all", details.path("title").asString());

    transport.exit(jobId, 0, "BUILD OK");
    awaitIdleWith(1);
    JobReceipt receipt = receipts().getFirst();
    assertEquals(JobStatus.COMPLETED, receipt.status());
    assertEquals(JobSource.KK, receipt.source());
    assertEquals("BUILD OK", receipt.report());
    assertNull(receipt.error());
    assertEquals("bg-0", receipt.toolCallId());
    assertEquals(calls + 1, echoGateway.calls());
    assertEquals(1, transport.launches());
    assertEquals(identity, latestStepIdentity());
    assertTrue(activeIdentity(jobId).isEmpty());
    awaitTrue(() -> jobRows() == 0, "delivered and exited job row is removed");
  }

  @Test
  void dueWaitReminderWakesTheParentAndRearmsWhenItReturnsToWaiting() {
    start("BG_SHELL|slow build", true);
    awaitWaiting();
    Long jobId = onlyJob();
    var identity = TurnControlCommands.identity(runtime, parentId);
    int calls = echoGateway.calls();
    var target = new WorkTarget(WorkTargetType.JOB_WAIT, parentId);
    var interval =
        Duration.ofMinutes(systemSettings.get().getAiRuntime().getJobWaitReminderMinutes());
    var firstWait =
        store.transaction(
            tx -> {
              tx.threads().lockTree(parentId);
              tx.threads().lock(parentId).orElseThrow();
              var wait = tx.work().findJobWait(parentId).orElseThrow();
              assertEquals(identity.controlId(), wait.controlId());
              assertEquals(
                  wait.startedAt().plus(interval),
                  tx.work().find(target).orElseThrow().availableAt());
              tx.work().requestAt(target, tx.now());
              return wait;
            });

    awaitTrue(
        () ->
            echoGateway.calls() == calls + 1
                && runtime.getThreadSnapshot(parentId).runtimeStatus()
                    == ThreadRuntimeStatus.WAITING,
        "due reminder wakes the model before it returns to waiting");
    var reminders =
        notifications().stream()
            .filter(notification -> notification.kind() == NotificationKind.JOB_WAIT_REMINDER)
            .toList();
    assertEquals(1, reminders.size());
    var notification = reminders.getFirst();
    assertEquals(parentId, notification.sourceThreadId());
    assertNull(notification.job());
    assertEquals(1, notification.waitReminder().jobs().size());
    var job = notification.waitReminder().jobs().getFirst();
    assertEquals(jobId.toString(), job.id());
    assertEquals(JobKind.SHELL, job.kind());
    assertEquals("slow build", job.title());
    assertTrue(
        echoGateway.contexts().getLast().contains("<job id=\"" + jobId + "\" kind=\"SHELL\""));
    store.readSnapshot(
        tx -> {
          var nextWait = tx.work().findJobWait(parentId).orElseThrow();
          assertNotEquals(firstWait.turnStartEntryId(), nextWait.turnStartEntryId());
          assertEquals(
              nextWait.startedAt().plus(interval),
              tx.work().find(target).orElseThrow().availableAt());
          return null;
        });
    assertTrue(receipts().isEmpty());
    assertEquals(1, transport.launches());

    transport.exit(jobId, 0, "done");
    awaitIdleWith(1);
    assertEquals(calls + 2, echoGateway.calls());
  }

  @ParameterizedTest
  @ValueSource(strings = {"EXIT", "TIMEOUT", "UNKNOWN"})
  void unsuccessfulEndingsAlsoResumeWithTheirStatus(String mode) {
    start("BG_SHELL|verify", true);
    awaitWaiting();
    Long jobId = onlyJob();
    int calls = echoGateway.calls();
    switch (mode) {
      case "EXIT" -> transport.exit(jobId, 7, "x".repeat(20_000) + "\n[last line]");
      case "TIMEOUT" -> transport.timeout(jobId, "partial output");
      default -> transport.lost(jobId);
    }
    awaitIdleWith(1);
    JobReceipt receipt = receipts().getFirst();
    assertEquals(calls + 1, echoGateway.calls());
    switch (mode) {
      case "EXIT" -> {
        assertEquals(JobStatus.FAILED, receipt.status());
        assertEquals("The command exited with code 7.", receipt.error());
        assertTrue(receipt.report().endsWith("[last line]"), "the tail explains the ending");
        assertTrue(receipt.report().getBytes(StandardCharsets.UTF_8).length <= 16 * 1024);
      }
      case "TIMEOUT" -> {
        assertEquals(JobStatus.TIMED_OUT, receipt.status());
        assertEquals("partial output", receipt.report());
      }
      default -> {
        assertEquals(JobStatus.UNKNOWN, receipt.status());
        assertNull(receipt.report());
      }
    }
  }

  @Test
  void separateEndingsWakeTheConversationSeparately() {
    start("BG_SHELL|first|second", true);
    awaitWaiting();
    awaitTrue(() -> transport.launches() == 2, "both commands start");
    int calls = echoGateway.calls();
    transport.exit(job("first"), 0, "one");
    awaitTrue(() -> receipts().size() == 1 && echoGateway.calls() == calls + 1, "first result");
    awaitWaiting();
    transport.exit(job("second"), 0, "two");
    awaitIdleWith(2);
    assertEquals(calls + 2, echoGateway.calls());
  }

  @Test
  void aCommandAndASubagentBothKeepTheConversationWaiting() {
    echoGateway.hold("inspect");
    start("BG_SHELL|serve|task:%s:inspect", true);
    awaitWaiting();
    awaitTrue(() -> echoGateway.started("inspect"), "subagent starts");
    transport.exit(job("serve"), 0, "served");
    awaitTrue(() -> receipts().size() == 1, "shell result is delivered");
    awaitWaiting();
    echoGateway.release("inspect");
    awaitIdleWith(2);
  }

  @Test
  void foregroundShellNulOutputIsReplacedBeforeHistoryWriteAndReadBack() {
    transport.foregroundOutput("fg-output", "a\u0000b");
    start("FG_SHELL|fg-output", true);
    awaitTrue(
        () ->
            runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.IDLE
                && echoGateway.calls() >= 2,
        "foreground shell result is written to history and the turn advances",
        20);
    assertTrue(toolResultTexts().contains("a\uFFFDb"), toolResultTexts().toString());
    assertFalse(toolResultTexts().contains("\u0000"), toolResultTexts().toString());
  }

  @Test
  void foregroundShellNulFailureMessageIsReplacedBeforeHistoryWriteAndReadBack() {
    transport.foregroundFailure("fg-error", "boom\u0000err");
    start("FG_ERROR|fg-error", true);
    awaitTrue(
        () ->
            runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.IDLE
                && echoGateway.calls() >= 2,
        "foreground shell failure is written to history and the turn advances",
        20);
    assertTrue(
        toolResultTexts().stream().anyMatch(text -> text.contains("boom\uFFFDerr")),
        toolResultTexts().toString());
    assertFalse(toolResultTexts().contains("\u0000"), toolResultTexts().toString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void foregroundToolRecoveryPersistsEarlyExitBeforeAttachReturnsAndNeverReinvokes(
      boolean recovered) throws Exception {
    var dispatched = new CompletableFuture<ClaimedWork>();
    var dispatcher = start("FG_SHELL|recover in-flight", true, dispatched::complete);
    var oldClaim = dispatched.get(15, TimeUnit.SECONDS);
    dispatcher.stop();
    var remote = registerInFlightTool(oldClaim);
    var expectedExit =
        recovered ? ExecutionExitState.REMOTE_ACKNOWLEDGED : ExecutionExitState.UNCONFIRMED;
    var attachCalls = new AtomicInteger();
    var handleClosed = new CountDownLatch(1);
    transport.onAttach =
        attach -> {
          attachCalls.incrementAndGet();
          assertEquals(remote.environmentId(), attach.environmentId());
          assertEquals(remote.executionId(), attach.invocationId());
          assertEquals("process.exec", attach.capability());
          assertEquals(ExecutionExitState.UNCONFIRMED, exitState(remote));
          if (recovered) {
            attach
                .listener()
                .onComplete(
                    new EnvironmentCapabilityResult(
                        remote.executionId().toString(),
                        List.of(new TextResultContent("recovered result")),
                        false,
                        "{\"process\":{\"outcome\":\"EXITED\",\"exitCode\":0}}"));
            attach.listener().onExitConfirmed();
            // Daemon may ACK once the callback returns, while the new local generation does not
            // exist yet.
            assertEquals(expectedExit, exitState(remote));
            assertEquals(
                List.of(remote.parentExecutionId()),
                store.readSnapshot(
                    tx ->
                        tx.exits().loadUnconfirmed(parentId).stream()
                            .map(ExecutionExitFact::executionId)
                            .toList()));
          } else {
            attach
                .listener()
                .onError(
                    new EnvironmentCapabilitySendUncertainException(
                        "invocation not found on daemon"));
          }
          assertEquals(0, transport.invokes.get());
          return new Handle(handleClosed::countDown);
        };

    var newClaim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.TOOL,
                        UUID.randomUUID(),
                        Duration.ofSeconds(30),
                        nodeInstanceId)
                    .orElseThrow());
    assertEquals(oldClaim.target(), newClaim.target());
    assertNotEquals(oldClaim.leaseToken(), newClaim.leaseToken());
    assertEquals(ProcessResult.STARTED, toolProcessor.process(newClaim));
    assertTrue(
        handleClosed.await(15, TimeUnit.SECONDS), "the recovered Run closes after settlement");

    var tool = store.readSnapshot(tx -> tx.tools().find(remote.invocationId()).orElseThrow());
    assertEquals(
        recovered ? ToolInvocationStatus.SUCCEEDED : ToolInvocationStatus.UNKNOWN, tool.status());
    if (!recovered) {
      assertEquals("REMOTE_UNCERTAIN", tool.error().kind());
    }
    assertEquals(remote.attempt(), tool.attempt());
    assertEquals(expectedExit, exitState(remote));
    assertTrue(store.readSnapshot(tx -> tx.work().find(newClaim.target())).isEmpty());
    assertEquals(1, attachCalls.get());
    assertEquals(0, transport.invokes.get());
  }

  private ExecutionExitFact registerInFlightTool(ClaimedWork oldClaim) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(parentId).orElseThrow();
          var ready = tx.tools().lockByAssistantEntry(thread.headEntryId()).getFirst();
          assertEquals(oldClaim.target().id(), ready.id());
          var allowed = ready.markApprovalNotRequired(tx.now());
          tx.tools().update(List.of(allowed));
          var running = allowed.markRunning(tx.now());
          tx.tools().update(List.of(running));
          var local =
              ExecutionExitLedger.register(
                  tx,
                  tx.nextId(),
                  parentId,
                  running.id(),
                  running.attempt(),
                  oldClaim.leaseToken(),
                  ExecutionExitKind.TOOL,
                  null,
                  null,
                  running.turnStartEntryId());
          var remote =
              ExecutionExitLedger.registerCapability(
                  tx,
                  tx.nextId(),
                  parentId,
                  running.id(),
                  running.attempt(),
                  oldClaim.leaseToken(),
                  local.executionId(),
                  running.binding().environmentId(),
                  "process.exec");
          // Hand the durable RUNNING work to a new lease without waiting for wall-clock expiry.
          assertTrue(tx.work().release(oldClaim));
          return remote;
        });
  }

  private ExecutionExitState exitState(ExecutionExitFact remote) {
    return store.readSnapshot(tx -> tx.exits().find(remote.executionId()).orElseThrow().state());
  }

  @Test
  void backgroundShellNulOutputIsReplacedBeforeJobResultWriteAndReadBack() {
    start("BG_SHELL|build", true);
    awaitWaiting();
    Long jobId = onlyJob();
    transport.exit(jobId, 0, "a\u0000b");
    awaitIdleWith(1, 20);
    assertEquals("a\uFFFDb", receipts().getFirst().report());
    assertFalse(receipts().getFirst().report().contains("\u0000"));
  }

  @Test
  void approvalPrecedesRegistration() {
    start("BG_SHELL|deploy", false);
    awaitTrue(
        () ->
            runtime.getThreadSnapshot(parentId).toolSiblings().stream()
                .anyMatch(tool -> tool.status() == ToolInvocationStatus.WAITING_APPROVAL),
        "background command waits for approval");
    assertEquals(0, jobRows());
    assertEquals(0, transport.launches());
  }

  @Test
  void reachingTheConversationLimitFailsTheCallWithoutRegistering() {
    start(
        "BG_SHELL|"
            + String.join("|", IntStream.rangeClosed(1, 17).mapToObj(i -> "c" + i).toList()),
        true);
    awaitWaiting();
    assertEquals(16, jobRows());
    var failures =
        runtime.getThreadHistory(parentId).path().entries().stream()
            .map(Entry::payload)
            .filter(MessagePayload.class::isInstance)
            .map(MessagePayload.class::cast)
            .filter(
                message ->
                    message.toolResultMetadata() != null
                        && message.toolResultMetadata().status() == ToolResultStatus.FAILED)
            .toList();
    assertEquals(1, failures.size());
    assertTrue(failures.getFirst().toString().contains("Background command not started"));
  }

  @Test
  void stopsShellWhileParentModelIsGenerating() {
    String prompt = "BG_SHELL|generating";
    echoGateway.hold("reply:" + prompt);
    var release = new CompletableFuture<Void>();
    transport.afterPublish = () -> release.orTimeout(10, TimeUnit.SECONDS).join();
    try {
      start(prompt, true);
      Long id = onlyJob();
      assertFalse(transport.cancelled(id));
      assertTrue(release.complete(null));
      awaitTrue(() -> echoGateway.started("reply:" + prompt), "parent model is generating");
      int calls = echoGateway.calls();
      runtime.stopRoot(parentId);
      assertTrue(transport.cancelled(id));
      transport.exit(id, 137, "terminated");
      awaitIdleWith(1);
      assertEquals(calls, echoGateway.calls());
    } finally {
      release.complete(null);
      echoGateway.release("reply:" + prompt);
    }
  }

  @Test
  void parentStopAlsoCancelsShellInItsSubagent() {
    start("ASYNC_TASK|%s|BG_SHELL|nested", true);
    awaitTrue(
        () -> !store.readSnapshot(tx -> tx.joins().loadIncompleteChildren(parentId)).isEmpty(),
        "child is delegated");
    Long childId =
        store.readSnapshot(
            tx -> tx.joins().loadIncompleteChildren(parentId).getFirst().childThreadId());
    Long id = onlyJob();
    assertEquals(
        childId,
        jdbc.queryForObject("select thread_id from harness_shell_job where id=?", Long.class, id));
    awaitTrue(
        () -> runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.WAITING,
        "parent waits for child");
    runtime.stopRoot(parentId);
    assertTrue(transport.cancelled(id));
    transport.exit(id, 137, "terminated");
    awaitTrue(
        () -> runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "parent settles after descendant exit");
  }

  @Test
  void httpStopTargetsOnlyTheDelegatedChildAndReplaysWhileShellExitIsPending() throws Exception {
    String close = "close:reply:BG_SHELL|nested";
    echoGateway.hold(close);
    Long jobId;
    Long childId;
    long earlyVersion;
    try {
      start("ASYNC_TASK|%s|BG_SHELL|nested", true);
      jobId = onlyJob();
      childId =
          store.readSnapshot(
              tx -> tx.joins().loadIncompleteChildren(parentId).getFirst().childThreadId());
      // 模型结果已物化时可以显示 WAITING，但 close 返回后的退出确认仍会推进版本。
      awaitTrue(
          () -> {
            var snapshot = runtime.getThreadSnapshot(childId);
            return echoGateway.started(close)
                && snapshot.runtimeStatus() == ThreadRuntimeStatus.WAITING
                && snapshot.unconfirmedExecutions().size() == 2;
          },
          "child waits for its shell before model exit confirmation");
      var early = runtime.getThreadSnapshot(childId);
      assertTrue(
          early.unconfirmedExecutions().stream()
              .anyMatch(exit -> exit.kind() == ExecutionExitKind.DRIVER));
      earlyVersion = early.thread().version();
    } finally {
      echoGateway.release(close);
    }
    awaitTrue(
        () -> runtime.getThreadSnapshot(childId).unconfirmedExecutions().size() == 1,
        "only shell exit remains pending");
    var child = runtime.getThreadSnapshot(childId);
    assertEquals(ThreadRuntimeStatus.WAITING, child.runtimeStatus());
    assertEquals(jobId, child.unconfirmedExecutions().getFirst().executionId());
    assertEquals(earlyVersion + 1, child.thread().version());
    var identity = activeIdentity(jobId).orElseThrow();
    UUID stopRequestId = UUID.randomUUID();
    try (var client = HttpClient.newHttpClient()) {
      String body =
          HarnessJson.STRICT.writeValueAsString(
              Map.of(
                  "controlId", identity.controlId().toString(),
                  "expectedVersion", Long.toString(child.thread().version()),
                  "stopRequestId", stopRequestId.toString()));
      var request =
          adminRequest(
                  URI.create(
                      "http://localhost:" + port + "/api/harness/threads/" + childId + "/stop"))
              .timeout(Duration.ofSeconds(15))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(202, response.statusCode(), response.body());
      var result = HarnessJson.STRICT.readTree(response.body());
      assertEquals("STOPPED", result.path("status").asText());
      var stopped = result.path("stoppedThreads");
      assertEquals(1, stopped.size());
      assertEquals(childId.toString(), stopped.get(0).path("threadId").asText());
      assertEquals(stopRequestId.toString(), stopped.get(0).path("stopRequestId").asText());

      var receipt =
          store.readSnapshot(tx -> tx.stops().findReceipt(childId, stopRequestId).orElseThrow());
      assertEquals(identity.actorId(), receipt.actorId());
      assertEquals(identity.controlId(), receipt.controlId());
      assertNotEquals(
          ThreadExecutionControl.STOPPED,
          runtime.getThreadSnapshot(parentId).thread().executionControl());
      assertTrue(transport.cancelled(jobId));
      assertEquals(
          ThreadRuntimeStatus.EXIT_PENDING, runtime.getThreadSnapshot(childId).runtimeStatus());

      var replay = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(202, replay.statusCode(), replay.body());
      var replayed = HarnessJson.STRICT.readTree(replay.body());
      assertEquals("REPLAYED", replayed.path("status").asText());
      assertEquals(stopped, replayed.path("stoppedThreads"));
    }
    transport.exit(jobId, 137, "terminated");
    awaitTrue(
        () -> runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "parent settles after the stopped child exits");
  }

  private boolean processJobs = true;

  @Test
  void stoppingReadyShellNeverStartsTheCommand() {
    processJobs = false;
    start("BG_SHELL|never-start", true);
    awaitWaiting();
    assertEquals(0, transport.launches());
    int calls = echoGateway.calls();
    runtime.stopRoot(parentId);
    awaitIdleWith(1);
    assertEquals(JobStatus.CANCELLED, receipts().getFirst().status());
    assertEquals(0, jobRows());
    assertEquals(0, transport.launches());
    assertEquals(calls, echoGateway.calls());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stopAndNaturalCompletionHaveOneReceiptInEitherOrder(boolean completesFirst) {
    start("BG_SHELL|race", true);
    awaitWaiting();
    Long id = onlyJob();
    if (completesFirst) {
      transport.exit(id, 0, "done");
      awaitIdleWith(1);
    }
    runtime.stopRoot(parentId);
    if (!completesFirst) {
      transport.exit(id, 0, "late done");
      awaitIdleWith(1);
    }
    assertEquals(1, receipts().size());
    assertEquals(
        completesFirst ? JobStatus.COMPLETED : JobStatus.CANCELLED, receipts().getFirst().status());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stopsWaitingShellAndRevokesItsIdentityBeforeExit(boolean revoked) {
    start("BG_SHELL|build", true);
    awaitWaiting();
    Long jobId = onlyJob();
    int calls = echoGateway.calls();
    if (revoked) {
      runtime.stopRevokedTurns(List.of(parentId), identity -> true, (identity, fact) -> true);
    } else {
      runtime.stopRoot(parentId);
    }
    assertTrue(transport.cancelled(jobId));
    assertTrue(activeIdentity(jobId).isEmpty());
    assertEquals(
        ThreadRuntimeStatus.EXIT_PENDING, runtime.getThreadSnapshot(parentId).runtimeStatus());
    assertEquals(
        JobStatus.STOPPING, runtime.getThreadSnapshot(parentId).jobs().getFirst().status());
    assertFalse(runtime.getThreadSnapshot(parentId).jobs().getFirst().stoppable());
    assertTrue(receipts().isEmpty());
    transport.exit(jobId, 137, "terminated");
    awaitIdleWith(1);
    assertEquals(JobStatus.CANCELLED, receipts().getFirst().status());
    assertEquals(calls, echoGateway.calls());
  }

  @Test
  void cancelsOneShellWithoutStoppingItsSiblingAndReplaysAfterDeletion() throws Exception {
    start("BG_SHELL|one|two", true);
    awaitWaiting();
    Long first = job("one");
    Long second = job("two");
    var identity = TurnControlCommands.identity(runtime, parentId);
    int calls = echoGateway.calls();
    assertThrows(
        DomainException.class,
        () ->
            runtime.cancelJob(
                parentId, JobSource.KK, first.toString(), nextId(), identity.controlId()));
    assertThrows(
        DomainException.class,
        () ->
            runtime.cancelJob(
                parentId, JobSource.KK, first.toString(), identity.actorId(), nextId()));
    runtime.cancelJob(
        parentId, JobSource.KK, first.toString(), identity.actorId(), identity.controlId());
    runtime.cancelJob(parentId, JobSource.KK, first.toString(), identity.actorId(), nextId());
    assertTrue(transport.cancelled(first));
    assertFalse(transport.cancelled(second));
    assertEquals(ThreadRuntimeStatus.WAITING, runtime.getThreadSnapshot(parentId).runtimeStatus());
    transport.exit(first, 137, "cancelled");
    awaitTrue(
        () -> receipts().size() == 1, "cancelled receipt is materialized without model input");
    assertEquals(calls, echoGateway.calls());
    runtime.cancelJob(parentId, JobSource.KK, first.toString(), identity.actorId(), nextId());
    assertThrows(
        DomainException.class,
        () -> runtime.cancelJob(parentId, JobSource.KK, first.toString(), nextId(), nextId()));
    transport.exit(second, 0, "done");
    awaitIdleWith(2);
    awaitTrue(
        () -> store.readSnapshot(tx -> tx.shellJobs().find(first)).isEmpty(),
        "the cancelled shell row is deleted before replay");
    runtime.cancelJob(parentId, JobSource.KK, first.toString(), identity.actorId(), nextId());
    assertEquals(1, receipts().stream().filter(r -> r.jobId().equals(first.toString())).count());
    var response =
        HttpClient.newHttpClient()
            .send(
                adminRequest(
                        URI.create(
                            "http://localhost:"
                                + port
                                + "/api/harness/threads/"
                                + parentId
                                + "/jobs/cancel"))
                    .header("Content-Type", "application/json")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            HarnessJson.STRICT.writeValueAsString(
                                Map.of(
                                    "source", "KK",
                                    "jobId", first.toString(),
                                    "controlId", nextId().toString()))))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(204, response.statusCode(), response.body());
  }

  @Test
  void automaticCompactionRetainsTheLiveShellInventory() {
    start("BG_SHELL|long-running", true);
    awaitWaiting();
    Long id = onlyJob();
    var identity = TurnControlCommands.identity(runtime, parentId);
    CompactionTestSettings.setKeepRecent(systemSettings);
    for (int index = 0; index < 2; index++) {
      int before = echoGateway.calls();
      runtime.submitTurn(
          new TurnCommand.Append(
              parentId,
              identity.actorId(),
              UUID.randomUUID(),
              identity.controlId(),
              AgentMessage.user(("history-" + index + " ").repeat(1600))),
          AcceptancePreflight.IDENTITY);
      awaitTrue(
          () ->
              echoGateway.calls() > before
                  && runtime.getThreadSnapshot(parentId).runtimeStatus()
                      == ThreadRuntimeStatus.WAITING,
          "history is committed");
    }
    echoGateway.contextLimitOnce("compact shell");
    runtime.submitTurn(
        new TurnCommand.Append(
            parentId,
            identity.actorId(),
            UUID.randomUUID(),
            identity.controlId(),
            AgentMessage.user("compact shell")),
        AcceptancePreflight.IDENTITY);
    awaitTrue(
        () ->
            echoGateway.contexts().stream()
                    .anyMatch(
                        text ->
                            text.contains("Running background tasks at compaction commit")
                                && text.contains(id.toString())
                                && text.contains("deadlineAt")
                                && text.contains("long-running"))
                && runtime.getThreadSnapshot(parentId).runtimeStatus()
                    == ThreadRuntimeStatus.WAITING,
        "next model request keeps shell identity after compaction");
    assertEquals(1, transport.launches());
    transport.exit(id, 0, "finished after compaction");
    awaitIdleWith(1);
  }

  @Test
  void liveShellPreventsSessionDeletion() {
    start("BG_SHELL|busy", true);
    awaitWaiting();
    onlyJob();
    Long session = runtime.getThreadSnapshot(parentId).thread().sessionId();
    assertThrows(
        DomainException.class,
        () ->
            runtime.deleteSessions(
                List.of(session),
                ids -> {
                  throw new AssertionError("must not delete relations");
                },
                ids -> {
                  throw new AssertionError("must not release refs");
                }));
  }

  private void start(String prompt, boolean yolo) {
    start(prompt, yolo, toolProcessor::process);
  }

  private HarnessWorkDispatcher start(
      String prompt, boolean yolo, Consumer<ClaimedWork> toolHandler) {
    Long owner = frozenAgent.ownerId();
    var workerConfig = builtinAgent("bg-worker", List.of());
    workerConfig.setTools(List.of("shell"));
    worker = agents.createAgent(owner, workerConfig);
    AgentCreateDTO config = builtinAgent("bg-parent", List.of(worker.getId()));
    config.setTools(List.of("shell", "task"));
    AgentDTO coordinator = agents.createAgent(owner, config);
    frozenAgent = resolveAgent(coordinator.getId());
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation -> Optional.of(new HostStamp(invocation.getArgument(0), new UUID(0, 1))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    var space = chatSpaces.create(owner, "background shell");
    Long environmentId = nextId();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, config) values (?, ?, ?, repeat('a',64), '{}'::jsonb)",
        environmentId,
        owner,
        "background-environment");
    jdbc.update(
        "insert into environment_connection(environment_id,cluster_node_id,lease_token,daemon_instance_id,route_generation,daemon_public_key,status,ready_metadata,last_seen_at,lease_until) values (?, ?, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), decode(repeat('01',32),'hex'), 'READY', '{\"daemonVersion\":\"fixture\",\"hostInfo\":{\"operatingSystem\":\"linux\",\"timeZone\":\"UTC\",\"userName\":\"fixture\",\"homeDirectory\":\"/srv/fixture-home\",\"tempDirectory\":\"/tmp\",\"architecture\":\"amd64\"}}'::jsonb, statement_timestamp(), statement_timestamp() + interval '1 hour')",
        environmentId,
        nodeInstanceId);
    parentId =
        sessionCreation
            .create(
                owner,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Background shell",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    coordinator.getId(),
                    List.of(
                        new HarnessUserMessageContentDTO.TextDTO(
                            prompt.replace("%s", worker.getName())))))
            .threadId();
    if (yolo) {
      jdbc.update(
          "update harness_thread set yolo_enabled_by_user_id = ? where id = ?", owner, parentId);
    }
    return startTestDispatcher(toolHandler);
  }

  private void awaitWaiting() {
    try {
      awaitTrue(
          () -> runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.WAITING,
          "conversation only waits for background work");
    } catch (AssertionError stuck) {
      var snapshot = runtime.getThreadSnapshot(parentId);
      throw new AssertionError(
          snapshot.runtimeStatus()
              + " tools="
              + snapshot.toolSiblings()
              + " work="
              + jdbc.queryForList("select * from durable_work")
              + " jobs="
              + jdbc.queryForList("select id, status, result from harness_shell_job")
              + " tail="
              + runtime.getThreadHistory(parentId).path().entries().getLast(),
          stuck);
    }
  }

  private List<String> toolResultTexts() {
    return runtime.getThreadHistory(parentId).path().entries().stream()
        .map(Entry::payload)
        .filter(MessagePayload.class::isInstance)
        .map(MessagePayload.class::cast)
        .flatMap(message -> message.message().contents().stream())
        .filter(ToolResultMessageContent.class::isInstance)
        .map(ToolResultMessageContent.class::cast)
        .flatMap(content -> content.contents().stream())
        .filter(TextMessageContent.class::isInstance)
        .map(content -> ((TextMessageContent) content).text())
        .toList();
  }

  private void awaitIdleWith(int results) {
    awaitIdleWith(results, AWAIT_SECONDS);
  }

  private void awaitIdleWith(int results, long seconds) {
    awaitTrue(
        () ->
            receipts().size() == results
                && runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "conversation converges after " + results + " results",
        seconds);
  }

  private Long onlyJob() {
    awaitTrue(() -> transport.launches() == 1, "command starts");
    return transport.jobs().getFirst();
  }

  private Long job(String command) {
    return transport.jobs().stream()
        .filter(id -> transport.arguments(id).path("command").asString().equals(command))
        .findFirst()
        .orElseThrow();
  }

  private int jobRows() {
    return jdbc.queryForObject("select count(*) from harness_shell_job", Integer.class);
  }

  private Optional<TurnIdentity> activeIdentity(Long jobId) {
    return runtime.findActiveExecution(jobId).map(ActiveExecution::turn);
  }

  private TurnIdentity latestStepIdentity() {
    return runtime.getThreadHistory(parentId).path().entries().reversed().stream()
        .map(Entry::payload)
        .filter(TurnStartPayload.class::isInstance)
        .map(payload -> ((TurnStartPayload) payload).identity())
        .findFirst()
        .orElseThrow();
  }

  private List<JobReceipt> receipts() {
    return notifications().stream().map(NotificationPayload::job).filter(Objects::nonNull).toList();
  }

  private List<NotificationPayload> notifications() {
    return runtime.getThreadHistory(parentId).path().entries().stream()
        .map(Entry::payload)
        .filter(NotificationPayload.class::isInstance)
        .map(NotificationPayload.class::cast)
        .toList();
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class TransportConfiguration {
    @Bean
    @Primary
    FakeTransport fakeTransport() {
      return new FakeTransport();
    }
  }

  /** 每次启动只记录；由测试决定何时以及如何结束。 */
  static final class FakeTransport implements EnvironmentCapabilityTransport {
    private record Call(
        JsonNode arguments, EnvironmentCapabilityExecutionListener listener, Handle handle) {}

    private record Attach(
        EnvironmentId environmentId,
        Long invocationId,
        String capability,
        EnvironmentCapabilityExecutionListener listener) {}

    private final AtomicInteger invokes = new AtomicInteger();
    private volatile Function<Attach, EnvironmentCapabilityExecutionHandle> onAttach =
        attach -> {
          throw new AssertionError("unexpected attach");
        };

    private volatile Runnable afterPublish = () -> {};
    private final Map<String, String> foregroundOutputs =
        Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, String> foregroundFailures =
        Collections.synchronizedMap(new LinkedHashMap<>());

    void foregroundOutput(String callId, String output) {
      foregroundOutputs.put(callId, output);
    }

    void foregroundFailure(String callId, String message) {
      foregroundFailures.put(callId, message);
    }

    boolean cancelled(Long id) {
      return calls.get(id).handle().isCancelled();
    }

    private final Map<Long, Call> calls = Collections.synchronizedMap(new LinkedHashMap<>());

    int launches() {
      return calls.size();
    }

    List<Long> jobs() {
      synchronized (calls) {
        return List.copyOf(calls.keySet());
      }
    }

    JsonNode arguments(Long job) {
      return calls.get(job).arguments();
    }

    void exit(Long job, int code, String output) {
      complete(job, output, code != 0, "{\"outcome\":\"EXITED\",\"exitCode\":" + code + "}");
    }

    void timeout(Long job, String output) {
      complete(job, output, true, "{\"outcome\":\"TIMED_OUT\"}");
    }

    void lost(Long job) {
      var listener = calls.get(job).listener();
      listener.onError(new EnvironmentCapabilitySendUncertainException("result is unavailable"));
      listener.onExitConfirmed();
    }

    private void complete(Long job, String output, boolean error, String process) {
      var listener = calls.get(job).listener();
      listener.onComplete(
          new EnvironmentCapabilityResult(
              job.toString(),
              List.of(new TextResultContent(output)),
              error,
              "{\"process\":" + process + "}"));
      listener.onExitConfirmed();
    }

    @Override
    public EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId environmentId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {
      invokes.incrementAndGet();
      String callId = request.call().id();
      String command =
          HarnessJson.STRICT.readTree(request.call().argumentsJson()).path("command").asString();
      if (foregroundOutputs.containsKey(command) || foregroundFailures.containsKey(command)) {
        String failure = foregroundFailures.get(command);
        if (failure != null) {
          listener.onError(new EnvironmentCapabilityFailedException(failure));
        } else {
          listener.onComplete(
              new EnvironmentCapabilityResult(
                  callId,
                  List.of(new TextResultContent(foregroundOutputs.get(command))),
                  false,
                  "{\"process\":{\"outcome\":\"EXITED\",\"exitCode\":0}}"));
        }
        listener.onExitConfirmed();
        return new Handle();
      }
      Long job = Long.valueOf(callId);
      var handle = new Handle();
      var previous =
          calls.putIfAbsent(
              job,
              new Call(
                  HarnessJson.STRICT.readTree(request.call().argumentsJson()), listener, handle));
      assertNull(previous, "a background command starts at most once");
      afterPublish.run();
      return handle;
    }

    @Override
    public EnvironmentCapabilityExecutionHandle attach(
        EnvironmentId environmentId,
        Long invocationId,
        String capability,
        EnvironmentCapabilityExecutionListener listener) {
      return onAttach.apply(new Attach(environmentId, invocationId, capability, listener));
    }
  }

  private static final class Handle implements EnvironmentCapabilityExecutionHandle {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Runnable onTerminate;

    private Handle() {
      this(() -> {});
    }

    private Handle(Runnable onTerminate) {
      this.onTerminate = onTerminate;
    }

    @Override
    public void cancel() {
      cancelled.set(true);
    }

    @Override
    public boolean isCancelled() {
      return cancelled.get();
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {
      onTerminate.run();
    }

    @Override
    public Duration terminalDeliveryGrace() {
      return Duration.ZERO;
    }
  }

  private AgentCreateDTO builtinAgent(String name, List<Long> subagentIds) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name + "-" + UUID.randomUUID());
    dto.setDriver("builtin");
    dto.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where name = 'acceptance-stub' and owner_user_id = ?",
            Long.class,
            frozenAgent.ownerId()));
    dto.setVariant("default");
    dto.setSubagentIds(subagentIds);
    return dto;
  }

  private AgentRuntime resolveAgent(Long agentId) {
    return new TransactionTemplate(transactionManager)
        .execute(status -> agentSnapshots.resolve(agentId, null));
  }

  private HarnessWorkDispatcher startTestDispatcher(Consumer<ClaimedWork> toolHandler) {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 64);
    ExecutorService drainExecutor =
        Executors.newSingleThreadExecutor(daemonThreads("thread-join-test-drain-"));
    ExecutorService workerExecutor =
        new ThreadPoolExecutor(
            4,
            4,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            daemonThreads("thread-join-test-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService pollScheduler =
        Executors.newSingleThreadScheduledExecutor(daemonThreads("thread-join-test-poll-"));
    testExecutors.add(drainExecutor);
    testExecutors.add(workerExecutor);
    testExecutors.add(pollScheduler);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            nodeInstanceId,
            store,
            config,
            drainExecutor,
            workerExecutor,
            pollScheduler,
            Map.of(
                WorkTargetType.THREAD,
                threadProcessor::process,
                BuiltinWorkType.MODEL,
                modelProcessor::process,
                WorkTargetType.TOOL,
                toolHandler,
                WorkTargetType.JOB_WAIT,
                jobWaitReminders::process,
                WorkTargetType.JOB,
                claim -> {
                  if (processJobs) {
                    shellJobProcessor.process(claim);
                  }
                }));
    testDispatchers.add(dispatcher);
    dispatcher.start();
    return dispatcher;
  }

  private static ThreadFactory daemonThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  private static void awaitTrue(BooleanSupplier condition, String message) {
    awaitTrue(condition, message, AWAIT_SECONDS);
  }

  private static void awaitTrue(BooleanSupplier condition, String message, long seconds) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while waiting for: " + message, interrupted);
      }
    }
    throw new AssertionError("timed out waiting for: " + message);
  }

  @AfterEach
  void stopTestDispatchers() throws InterruptedException {
    for (HarnessWorkDispatcher dispatcher : testDispatchers) {
      dispatcher.stop();
    }
    testDispatchers.clear();
    for (ExecutorService executor : testExecutors) {
      executor.shutdownNow();
    }
    for (ExecutorService executor : testExecutors) {
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("test executor did not terminate: " + executor);
      }
    }
    testExecutors.clear();
  }
}
