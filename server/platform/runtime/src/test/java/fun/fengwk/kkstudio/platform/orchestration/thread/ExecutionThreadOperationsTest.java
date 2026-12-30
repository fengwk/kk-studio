package fun.fengwk.kkstudio.platform.orchestration.thread;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadSettingsQuery;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalRuntimeCapabilityProjection;
import fun.fengwk.kkstudio.platform.harness.local.LocalSubagentQuery;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.harness.thread.query.EnvironmentWaitProjectionService;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTestRequests;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

class ExecutionThreadOperationsTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Long ACTOR = nextTestId();
  private static final Long SPACE = nextTestId();
  private static final Long ENV = nextTestId();
  private static final Long SOURCE = nextTestId();
  private static final Long SOURCE_EXECUTION = nextTestId();
  private static final Long ROOT_SESSION = nextTestId();
  private static final Long SOURCE_CONTROL = nextTestId();
  private static final Long TARGET = nextTestId();
  private static final Long TARGET_SESSION = nextTestId();
  private static final Long TARGET_CONTROL = nextTestId();
  private static final Long TARGET_AGENT = nextTestId();
  private static final Long HEAD = nextTestId();
  private static final Long JOB = nextTestId();

  private final Execution execution =
      new Execution(
          SOURCE_CONTROL,
          ACTOR,
          ROOT_SESSION,
          ROOT_SESSION,
          SOURCE,
          SPACE,
          ENV,
          "/source",
          nextTestId());
  private final HarnessExecutionLookup executions = mock(HarnessExecutionLookup.class);
  private final HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
  private final SpaceAccess spaceAccess = mock(SpaceAccess.class);
  private final ThreadOperationAdmission admission = mock(ThreadOperationAdmission.class);
  private final HarnessTurnAuthorization turnAuthorization = mock(HarnessTurnAuthorization.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final HarnessTurnSubmissionService submission = mock(HarnessTurnSubmissionService.class);
  private ExecutionOperations operations;
  private final HarnessThreadSettingsQuery query = mock(HarnessThreadSettingsQuery.class);

  @BeforeEach
  void setup() {
    var visibility = new HarnessVisibility(spaceAccess, placements);
    var scope = new HarnessThreadExecutionAccess(executions, visibility, admission);
    var tx = mock(PlatformTransactionManager.class);
    when(tx.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
    var threads =
        new HarnessThreadService(
            runtime,
            mock(UsageCostProjectionService.class),
            mock(EnvironmentWaitProjectionService.class),
            mock(HarnessThreadTreeActorQuery.class),
            visibility,
            turnAuthorization,
            mock(AgentRuntimeReader.class),
            mock(HarnessResponseCatalog.class),
            submission,
            mock(LocalRuntimeCapabilityProjection.class),
            mock(EnvironmentHostQueries.class),
            mock(LocalSubagentQuery.class),
            tx,
            admission);
    ObjectProvider<HarnessThreadService> services = mock(ObjectProvider.class);
    ObjectProvider<HarnessThreadSettingsQuery> settings = mock(ObjectProvider.class);
    when(services.getObject()).thenReturn(threads);
    when(settings.getObject()).thenReturn(query);
    var selection = new ExecutionThreadSelectionOperations(services, settings, scope, JSON);
    operations =
        new ExecutionOperations(
            ExecutionTestRequests.grants("READ", "COLLABORATE"),
            executions,
            List.of(
                new ExecutionThreadJobsOperation(services, scope, JSON),
                selection.threadAgents(),
                selection.threadAgent(),
                selection.threadModels(),
                selection.threadModel(),
                new ExecutionThreadCompactOperation(services, scope, JSON),
                new ExecutionThreadAbandonOperation(services, scope, JSON),
                new ExecutionThreadCancelJobOperation(services, scope, JSON)));
    when(executions.find(SOURCE_EXECUTION)).thenReturn(Optional.of(execution));
    when(executions.findInAdmission(SOURCE_EXECUTION)).thenReturn(Optional.of(execution));
    visible(SOURCE, ROOT_SESSION);
    visible(TARGET, TARGET_SESSION);
  }

  @Test
  void selectionSeparatesCurrentBranchFromAvailableChoices() {
    var branch = new HarnessBranchSettingsDTO();
    branch.setAgentId(TARGET_AGENT.toString());
    branch.setModelName("chosen");
    var snapshot = mock(HarnessThreadSettingsQuery.Settings.class);
    when(snapshot.threadId()).thenReturn(TARGET.toString());
    when(snapshot.branchSettings()).thenReturn(branch);
    when(query.get(any())).thenReturn(snapshot);
    var agent = data(call("agent", TARGET.toString()));
    assertThat(agent.path("agentId").asString()).isEqualTo(TARGET_AGENT.toString());
    assertThat(agent.has("modelName")).isFalse();
    var model = data(call("model", TARGET.toString()));
    assertThat(model.path("modelName").asString()).isEqualTo("chosen");
    assertThat(model.has("agentId")).isFalse();
    for (String op : List.of("agents", "models")) {
      var offered = data(call(op, TARGET.toString()));
      assertThat(offered.path("items").isArray()).isTrue();
      assertThat(offered.has("branchSettings")).isFalse();
    }
  }

  @Test
  void rejectsNoncanonicalOperandsAndWrongShapeBeforeBusiness() {
    String thread = TARGET.toString();
    invalid("agents", "--json");
    invalid("jobs", thread, "--detail", "true");
    invalid("compact", thread, "--head", "0" + HEAD);
    invalid("compact", "--head", HEAD.toString(), thread);
    invalid("abandon", thread, "--execution", HEAD.toString(), "--expect-version", "00");
    invalid("cancel-job", thread, "--control", TARGET_CONTROL.toString(), "--job", "native:12");
    invalid(
        "cancel-job", thread, "--control", TARGET_CONTROL.toString(), "--control", JOB.toString());
    verifyNoInteractions(placements, runtime, turnAuthorization, admission);
  }

  @Test
  void rejectsPrivateAndInvisibleTargetsButAllowsAnotherMembership() {
    Long child = nextTestId();
    Long hiddenSession = nextTestId();
    Long invisible = nextTestId();
    Long foreignSession = nextTestId();
    Long foreign = nextTestId();
    when(placements.threadRoots(List.of(child)))
        .thenReturn(List.of(new ThreadRoot(child, SOURCE, ROOT_SESSION, ThreadKind.USER)));
    visible(invisible, hiddenSession);
    when(spaceAccess.visiblePlacement(ACTOR, hiddenSession)).thenReturn(Optional.empty());
    visible(foreign, foreignSession);
    when(spaceAccess.visiblePlacement(ACTOR, foreignSession))
        .thenReturn(Optional.of(new Placement(nextTestId(), ENV, "/foreign")));
    for (Long hidden : List.of(child, invisible, nextTestId())) {
      assertForbidden(call("jobs", hidden.toString()));
      assertForbidden(call("compact", hidden.toString(), "--head", HEAD.toString()));
    }
    verifyNoInteractions(runtime, turnAuthorization, admission, submission);
    snapshot(foreign, null, List.of());
    assertThat(data(call("jobs", foreign.toString())).path("threadId").asString())
        .isEqualTo(foreign.toString());
  }

  @Test
  void jobsDefaultToSourceAndExposeOnlyAnActualTargetControlAndManagedJobId() {
    var active = turn(ACTOR);
    snapshot(SOURCE, null, List.of());
    snapshot(
        TARGET, active, List.of(job(JobSource.KK, "subagent"), job(JobSource.NATIVE, "native")));
    assertThat(data(call("jobs")).path("threadId").asString()).isEqualTo(SOURCE.toString());
    var jobs = data(call("jobs", TARGET.toString()));
    assertThat(jobs.path("controlId").asString()).isEqualTo(TARGET_CONTROL.toString());
    var managed = jobs.path("jobs").get(0);
    var nativeJob = jobs.path("jobs").get(1);
    assertThat(managed.path("jobId").asString()).isEqualTo(JOB.toString());
    assertThat(managed.path("canCancel").asBoolean()).isTrue();
    assertThat(managed.has("childThreadId")).isFalse();
    assertThat(managed.has("activity")).isFalse();
    assertThat(nativeJob.path("source").asString()).isEqualTo("NATIVE");
    assertThat(nativeJob.path("jobId").isNull()).isTrue();
    assertThat(nativeJob.path("canCancel").asBoolean()).isFalse();
    assertThat(nativeJob.path("cancelUnavailableReason").asString())
        .isEqualTo("NATIVE_JOB_ID_UNSUPPORTED");
  }

  @Test
  void boundsJobResultsByRowsAndEncodedBytes() {
    snapshot(TARGET, turn(ACTOR), Collections.nCopies(101, job(JobSource.KK, "short")));
    var bounded = data(call("jobs", TARGET.toString()));
    assertThat(bounded.path("truncated").asBoolean()).isTrue();
    assertThat(bounded.path("jobs").size()).isEqualTo(100);

    snapshot(
        TARGET, turn(ACTOR), Collections.nCopies(100, job(JobSource.KK, "\u0007".repeat(200))));
    assertThat(data(call("jobs", TARGET.toString())).path("code").asString())
        .isEqualTo("RESULT_TOO_LARGE");
  }

  @Test
  void sourceRevocationBeforeDeliverySuppressesReadProjection() {
    snapshot(TARGET, turn(ACTOR), List.of(job(JobSource.KK, "running")));
    when(executions.find(SOURCE_EXECUTION))
        .thenReturn(Optional.of(execution), Optional.of(execution), Optional.empty());
    assertForbidden(call("jobs", TARGET.toString()));
    verify(runtime).getCurrentThreadSnapshot(TARGET);
  }

  @Test
  void cancelsOnlyAgainstOtherAgentsExactLiveControlAndLocksBeforeRechecking() {
    var targetTurn = turn(ACTOR);
    when(runtime.findActiveTurn(TARGET)).thenReturn(Optional.of(targetTurn));
    assertThat(data(cancel(TARGET_CONTROL)).path("controlId").asString())
        .isEqualTo(TARGET_CONTROL.toString());
    var order = inOrder(turnAuthorization, executions, runtime);
    order.verify(turnAuthorization).lockActive(ACTOR, TARGET, targetTurn);
    order.verify(executions).findInAdmission(SOURCE_EXECUTION);
    order.verify(runtime).requireActiveTurnInAdmission(TARGET, targetTurn);
    order.verify(runtime).cancelJob(TARGET, JobSource.KK, JOB.toString(), ACTOR, TARGET_CONTROL);

    var rejected = data(cancel(SOURCE_CONTROL));
    assertThat(rejected.path("code").asString()).isEqualTo("TURN_TARGET_INACTIVE");
    assertThat(rejected.path("outcome").asString()).isEqualTo("NOT_STARTED");
    verify(runtime, never()).cancelJob(any(), any(), any(), any(), eq(SOURCE_CONTROL));
  }

  @Test
  void staleTargetControlAtMutationCannotSucceedAsAHistoricalJobReplay() {
    var targetTurn = turn(ACTOR);
    when(runtime.findActiveTurn(TARGET)).thenReturn(Optional.of(targetTurn));
    doThrow(DomainException.conflict("TURN_TARGET_INACTIVE", "turn changed"))
        .when(runtime)
        .requireActiveTurnInAdmission(TARGET, targetTurn);
    assertThat(data(cancel(TARGET_CONTROL)).path("code").asString())
        .isEqualTo("TURN_TARGET_INACTIVE");
    verify(runtime, never()).cancelJob(any(), any(), any(), any(), any());
  }

  @Test
  void neverCancelsForAnotherActorOrAfterSourceRevocationInTheWriteTransaction() {
    when(runtime.findActiveTurn(TARGET)).thenReturn(Optional.of(turn(nextTestId())));
    assertForbidden(cancel(TARGET_CONTROL));
    verifyNoInteractions(turnAuthorization);
    var ownTurn = turn(ACTOR);
    when(runtime.findActiveTurn(TARGET)).thenReturn(Optional.of(ownTurn));
    when(executions.findInAdmission(SOURCE_EXECUTION)).thenReturn(Optional.empty());
    assertForbidden(cancel(TARGET_CONTROL));
    verify(turnAuthorization).lockActive(ACTOR, TARGET, ownTurn);
    verify(runtime, never()).cancelJob(any(), any(), any(), any(), any());
  }

  @Test
  void compactAndAbandonReturnSmallAcceptancesAndRetainBusinessConflicts() {
    Long compactionEntry = nextTestId();
    when(submission.compactIdleForExecution(any(), eq(HEAD)))
        .thenReturn(
            new CompactThreadResult(thread(null), TARGET_CONTROL, compactionEntry, nextTestId()));
    var compact = data(call("compact", TARGET.toString(), "--head", HEAD.toString()));
    assertThat(compact.path("compactionStartEntryId").asString())
        .isEqualTo(compactionEntry.toString());
    assertThat(compact.path("controlId").asString()).isEqualTo(TARGET_CONTROL.toString());
    assertThat(compact.has("childThreadId")).isFalse();
    when(submission.compactIdleForExecution(any(), eq(HEAD)))
        .thenThrow(DomainException.conflict("MANUAL_COMPACTION_UNAVAILABLE", "NOTHING_TO_COMPACT"));
    var unavailable = data(call("compact", TARGET.toString(), "--head", HEAD.toString()));
    assertThat(unavailable.path("code").asString()).isEqualTo("MANUAL_COMPACTION_UNAVAILABLE");
    assertThat(unavailable.path("outcome").asString()).isEqualTo("NOT_STARTED");
    assertThat(unavailable.path("disabledReason").asString()).isEqualTo("NOTHING_TO_COMPACT");

    Long exit = nextTestId();
    var abandoned = new ExecutionExitAbandonment.Target(TARGET, nextTestId(), turn(ACTOR));
    when(runtime.findExecutionAbandonmentTarget(TARGET, exit)).thenReturn(Optional.of(abandoned));
    doThrow(DomainException.conflict("STALE_VERSION", "version changed"))
        .when(runtime)
        .abandonExecution(TARGET, exit, ACTOR, abandoned, 5L);
    var abandon =
        data(
            call(
                "abandon",
                TARGET.toString(),
                "--expect-version",
                "6",
                "--execution",
                exit.toString()));
    assertThat(abandon.path("executionId").asString()).isEqualTo(exit.toString());
    assertThat(abandon.has("exited")).isFalse();
    verify(runtime).abandonExecution(TARGET, exit, ACTOR, abandoned, 6L);
    assertThat(
            data(call(
                    "abandon",
                    TARGET.toString(),
                    "--execution",
                    exit.toString(),
                    "--expect-version",
                    "5"))
                .path("code")
                .asString())
        .isEqualTo("STALE_VERSION");
    verify(runtime, never()).getThreadSnapshot(any(), any());
  }

  private void visible(Long id, Long session) {
    when(placements.threadRoots(List.of(id)))
        .thenReturn(List.of(new ThreadRoot(id, id, session, ThreadKind.USER)));
    when(spaceAccess.visiblePlacement(ACTOR, session))
        .thenReturn(Optional.of(new Placement(SPACE, ENV, "/target")));
  }

  private void snapshot(Long thread, TurnIdentity turn, List<JobView> jobs) {
    var snapshot = mock(ThreadSnapshot.class);
    when(snapshot.activeIdentity()).thenReturn(turn);
    when(snapshot.jobs()).thenReturn(jobs);
    when(snapshot.runtimeStatus()).thenReturn(ThreadRuntimeStatus.WAITING);
    when(runtime.getCurrentThreadSnapshot(thread)).thenReturn(snapshot);
  }

  private static JobView job(JobSource source, String title) {
    return new JobView(
        JOB.toString(),
        JobKind.SUBAGENT,
        JobStatus.RUNNING,
        title,
        null,
        null,
        "omit activity",
        null,
        null,
        null,
        nextTestId(),
        Instant.EPOCH,
        null,
        null,
        true,
        source);
  }

  private static TurnIdentity turn(Long actor) {
    return new TurnIdentity(
        TARGET_CONTROL,
        actor,
        SPACE,
        new TurnIdentity.AgentRef(TARGET_AGENT, ACTOR, "builtin"),
        new TurnIdentity.Placement(ENV, ACTOR, "/target"),
        List.of());
  }

  private static ThreadState thread(Long yolo) {
    return new ThreadState(
        TARGET,
        TARGET_SESSION,
        null,
        HEAD,
        "0".repeat(64),
        "main",
        TARGET,
        yolo,
        ThreadKind.USER,
        null,
        ThreadExecutionControl.RUNNABLE,
        0,
        1,
        1,
        Instant.EPOCH,
        Instant.EPOCH);
  }

  private ExecutionResult cancel(Long control) {
    return call(
        "cancel-job", TARGET.toString(), "--job", JOB.toString(), "--control", control.toString());
  }

  private ExecutionResult call(String action, String... args) {
    return operations.handle(
        EnvironmentId.of(ENV),
        ExecutionCall.newBuilder()
            .setOperation("thread." + action)
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(SOURCE_EXECUTION)
                    .setControlId(SOURCE_CONTROL)
                    .setCwd(execution.cwd()))
            .addAllArgs(List.of(args))
            .build());
  }

  private void invalid(String action, String... args) {
    assertThat(call(action, args).getErrorCode())
        .isEqualTo(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private static void assertForbidden(ExecutionResult result) {
    assertThat(result.getErrorCode()).isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    assertThat(result.hasResultJson()).isFalse();
  }

  private static JsonNode data(ExecutionResult result) {
    assertThat(result.hasResultJson()).as("result: %s", result.getOutcomeCase()).isTrue();
    return JSON.readTree(result.getResultJson());
  }
}
