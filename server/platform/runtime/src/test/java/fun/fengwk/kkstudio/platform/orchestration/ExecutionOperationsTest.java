package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class ExecutionOperationsTest {
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID AGENT = UUID.randomUUID();
  private static final UUID AGENT_OWNER = UUID.randomUUID();
  private static final UUID SESSION = UUID.randomUUID();
  private static final UUID ROOT = UUID.randomUUID();
  private static final UUID SPACE = UUID.randomUUID();
  private static final UUID TURN = UUID.randomUUID();
  private static final UUID EXECUTION = UUID.randomUUID();
  private static final UUID ENVIRONMENT = UUID.randomUUID();
  private static final String CWD = "/workspace/project";

  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final SpaceDirectoryInputs directory = mock(SpaceDirectoryInputs.class);
  private final SpaceRelations spaces = mock(SpaceRelations.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
  private final EnvironmentService environmentService = mock(EnvironmentService.class);
  private final ObjectMapper json = new ObjectMapper();
  private HarnessExecutionLookup lookup;
  private ExecutionOperations operations;

  @BeforeEach
  void setUp() {
    when(runtimes.getObject()).thenReturn(runtime);
    lookup = new HarnessExecutionLookup(runtimes, access, placements, workspaces);
    when(placements.threadRoots(List.of(ROOT)))
        .thenReturn(List.of(new ThreadRoot(ROOT, ROOT, SESSION, ThreadKind.USER)));
    when(workspaces.find(ROOT))
        .thenReturn(
            Optional.of(
                new ThreadWorkspaces.Directory(SESSION, ENVIRONMENT, WorkspaceMode.EXISTING, CWD)));
    operations =
        new ExecutionOperations(
            lookup,
            List.of(new ExecutionEnvironmentList(directory, spaces, environmentService, json)));
    when(runtime.findActiveExecution(EXECUTION)).thenReturn(Optional.of(activeExecution()));
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, CWD)));
  }

  @Test
  void looksUpSameExecutionAndDispatchesOnlyForMatchingSourceAndTurn() {
    ExecutionCall request = call(TURN, "env.list");
    when(directory.environmentCandidates()).thenReturn(List.of());

    var result = operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), request);

    assertTrue(result.hasResultJson());
    assertEquals("{\"environments\":[]}", result.getResultJson());
    verify(runtime).findActiveExecution(EXECUTION);

    var wrongSource = operations.handle(EnvironmentId.parse(UUID.randomUUID().toString()), request);
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, wrongSource.getErrorCode());

    var wrongTurn =
        operations.handle(
            EnvironmentId.parse(ENVIRONMENT.toString()), call(UUID.randomUUID(), "env.list"));
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, wrongTurn.getErrorCode());

    ExecutionCall wrongCwd =
        request.toBuilder()
            .setExecution(request.getExecution().toBuilder().setCwd("/another/project"))
            .build();
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), wrongCwd).getErrorCode());
  }

  @Test
  void dispatchesControlInvocationIdToOperation() {
    var seenOperationId = new AtomicReference<String>();
    var handler =
        new ExecutionOperations(
            lookup,
            List.of(
                new ExecutionOperations.Operation() {
                  @Override
                  public String name() {
                    return "test";
                  }

                  @Override
                  public ExecutionResult execute(
                      ExecutionLookup.Execution execution, List<String> args) {
                    return ExecutionOperations.success(json, Map.of("ok", true));
                  }

                  @Override
                  public ExecutionResult execute(
                      ExecutionLookup.Execution execution, List<String> args, String operationId) {
                    seenOperationId.set(operationId);
                    return ExecutionOperations.success(json, Map.of("ok", true));
                  }
                }));

    handler.handle(
        EnvironmentId.parse(ENVIRONMENT.toString()), "daemon-message-id", call(TURN, "test"));

    assertEquals("daemon-message-id", seenOperationId.get());
  }

  @Test
  void envExecReceiptUsesAuthenticatedSourceWithoutActiveExecutionLookup() {
    var observed = new AtomicReference<String>();
    var receiptOperations =
        new ExecutionOperations(
            executionId -> {
              throw new AssertionError("receipt must not require active execution lookup");
            },
            List.of(
                new ExecutionOperations.Operation() {
                  @Override
                  public String name() {
                    return "env.exec";
                  }

                  @Override
                  public ExecutionResult execute(
                      ExecutionLookup.Execution execution, List<String> args) {
                    throw new AssertionError("receipt must use the receipt handler");
                  }

                  @Override
                  public ExecutionResult receipt(
                      EnvironmentId source,
                      UUID sourceExecutionId,
                      UUID controlId,
                      List<String> args) {
                    observed.set(
                        source.value()
                            + ":"
                            + sourceExecutionId
                            + ":"
                            + controlId
                            + ":"
                            + args.getFirst());
                    return ExecutionOperations.success(json, Map.of("confirmed", true));
                  }
                }));

    var result =
        receiptOperations.handle(
            EnvironmentId.parse(ENVIRONMENT.toString()),
            call(TURN, "env.exec", "not-started", UUID.randomUUID().toString()));

    assertTrue(result.hasResultJson());
    assertEquals(ENVIRONMENT + ":" + EXECUTION + ":" + TURN + ":not-started", observed.get());
  }

  @Test
  void actorLosingVisibilityOnTheNextLookupIsDenied() {
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, CWD)), Optional.empty());
    ExecutionCall request = call(TURN, "env.list");
    when(directory.environmentCandidates()).thenReturn(List.of());

    assertTrue(
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), request).hasResultJson());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), request).getErrorCode());
  }

  @Test
  void rejectsUnavailableOperationsAndInvalidArgumentsAfterAuthorization() {
    ExecutionCall unavailable = call(TURN, "space.inspect");
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), unavailable).getErrorCode());

    ExecutionCall invalid = call(TURN, "env.list", "unexpected");
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), invalid).getErrorCode());
  }

  @Test
  void environmentListIncludesOnlyOwnedOrSharedCandidatesAndUsesServiceReadiness()
      throws Exception {
    UUID owned = UUID.randomUUID();
    UUID connecting = UUID.randomUUID();
    UUID shared = UUID.randomUUID();
    UUID privateToOther = UUID.randomUUID();
    // Sharing is checked against the actual candidate owner rather than a caller-supplied owner.
    UUID sharedOwner = UUID.randomUUID();
    when(directory.environmentCandidates())
        .thenReturn(
            List.of(
                new SpaceDirectoryInputs.Environment(owned, "owned", ACTOR),
                new SpaceDirectoryInputs.Environment(connecting, "connecting", ACTOR),
                new SpaceDirectoryInputs.Environment(shared, "shared", sharedOwner),
                new SpaceDirectoryInputs.Environment(
                    privateToOther, "private", UUID.randomUUID())));
    when(spaces.shared(SPACE, AssetKind.ENVIRONMENT, shared, sharedOwner)).thenReturn(true);
    when(environmentService.summaryStatus(EnvironmentId.of(owned)))
        .thenReturn(EnvironmentSummaryStatus.offline());
    when(environmentService.summaryStatus(EnvironmentId.of(connecting)))
        .thenReturn(new EnvironmentSummaryStatus(EnvironmentStatus.CONNECTING, null));
    when(environmentService.summaryStatus(EnvironmentId.of(shared)))
        .thenReturn(new EnvironmentSummaryStatus(EnvironmentStatus.READY, null));

    var result =
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), call(TURN, "env.list"));
    var values = json.readTree(result.getResultJson()).get("environments");

    assertEquals(3, values.size());
    assertEquals("owned", values.get(0).get("name").asString());
    assertFalse(values.get(0).get("online").asBoolean());
    assertEquals("connecting", values.get(1).get("name").asString());
    assertFalse(values.get(1).get("online").asBoolean());
    assertEquals("shared", values.get(2).get("name").asString());
    assertTrue(values.get(2).get("online").asBoolean());
    assertFalse(result.hasErrorCode());
    verify(environmentService).summaryStatus(EnvironmentId.of(owned));
    verify(environmentService).summaryStatus(EnvironmentId.of(connecting));
    verify(environmentService).summaryStatus(EnvironmentId.of(shared));
  }

  private static ActiveExecution activeExecution() {
    var identity =
        new TurnIdentity(
            TURN,
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "builtin"),
            new TurnIdentity.Placement(ENVIRONMENT, ACTOR, CWD),
            List.of(),
            0);
    return new ActiveExecution(
        identity, SESSION, ROOT, EnvironmentId.parse(ENVIRONMENT.toString()));
  }

  private static ExecutionCall call(UUID turn, String operation, String... args) {
    return ExecutionCall.newBuilder()
        .setExecution(
            ExecutionIdentity.newBuilder()
                .setExecutionId(EXECUTION.toString())
                .setControlId(turn.toString())
                .setCwd(CWD))
        .setOperation(operation)
        .addAllArgs(List.of(args))
        .build();
  }
}
