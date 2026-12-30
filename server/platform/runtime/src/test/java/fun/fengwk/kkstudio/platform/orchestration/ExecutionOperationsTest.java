package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransferPhase;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class ExecutionOperationsTest {
  private static final Long ACTOR = nextId();
  private static final Long AGENT = nextId();
  private static final Long AGENT_OWNER = nextId();
  private static final Long SESSION = nextId();
  private static final Long ROOT = nextId();
  private static final Long SPACE = nextId();
  private static final Long TURN = nextId();
  private static final Long EXECUTION = nextId();
  private static final Long ENVIRONMENT = nextId();
  private static final String CWD = "/workspace/project";

  private final ObjectProvider<HarnessRuntime> runtimes = mock(ObjectProvider.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);
  private final HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
  private final ObjectMapper json = new ObjectMapper();
  private HarnessExecutionLookup lookup;
  private final AgentShareService agents = mock(AgentShareService.class);
  private ExecutionOperations operations;

  @BeforeEach
  void setUp() {
    when(agents.effectiveCliPermissions(ACTOR, AGENT, true))
        .thenReturn(List.of("READ", "COLLABORATE"));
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
            agents,
            lookup,
            List.of(
                new ExecutionOperations.Operation() {
                  @Override
                  public String name() {
                    return "user.show";
                  }

                  @Override
                  public ExecutionResult execute(ExecutionRequest request) {
                    return request.args().isEmpty()
                        ? ExecutionOperations.success(json, Map.of("ok", true))
                        : ExecutionOperations.invalid();
                  }
                }));
    when(runtime.findActiveExecution(EXECUTION)).thenReturn(Optional.of(activeExecution()));
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, CWD)));
  }

  @Test
  void deniesRegisteredOperationsOutsidePublicVocabulary() {
    var unknown = mock(ExecutionOperations.Operation.class);
    when(unknown.name()).thenReturn("test.query");
    var handler = new ExecutionOperations(agents, lookup, List.of(unknown));
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        handler.handle(EnvironmentId.of(ENVIRONMENT), call(TURN, "test.query")).getErrorCode());
  }

  @Test
  void capabilitiesRequireAnIdentifiedAgentAndMatchingHost() {
    var call = call(TURN, "cli.capabilities");
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.of(nextId()), call).getErrorCode());
    var missingAgent =
        new Execution(TURN, ACTOR, SESSION, SESSION, ROOT, SPACE, ENVIRONMENT, CWD, null);
    var handler = new ExecutionOperations(agents, id -> Optional.of(missingAgent), List.of());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        handler.handle(EnvironmentId.of(ENVIRONMENT), call).getErrorCode());
    verifyNoInteractions(agents);
  }

  @Test
  void capabilitiesAndDispatchUseTheSameLiveIntersection() {
    var source = EnvironmentId.of(ENVIRONMENT);
    var capabilities = call(TURN, "cli.capabilities");
    var delete = mock(ExecutionOperations.Operation.class);
    when(delete.name()).thenReturn("user.agent.delete");
    var handler = new ExecutionOperations(agents, lookup, List.of(delete));
    var read = operations.handle(source, capabilities).getResultJson();
    assertTrue(read.contains("\"skill.list\""));
    assertFalse(read.contains("cli.capabilities"));
    assertFalse(read.contains("user.agent.delete"));
    for (String grant : List.of("MANAGE_AGENT", "DELETE")) {
      when(agents.effectiveCliPermissions(ACTOR, AGENT, true)).thenReturn(List.of(grant));
      assertFalse(
          handler.handle(source, capabilities).getResultJson().contains("user.agent.delete"));
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          handler.handle(source, call(TURN, delete.name())).getErrorCode());
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          operations.handle(source, call(TURN, "user.show")).getErrorCode());
    }
    when(agents.effectiveCliPermissions(ACTOR, AGENT, true))
        .thenReturn(List.of("MANAGE_AGENT", "DELETE"));
    assertTrue(
        handler.handle(source, capabilities).getResultJson().contains("\"user.agent.delete\""));
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        handler.handle(source, call(TURN, "cli.capabilities", "extra")).getErrorCode());
    when(agents.effectiveCliPermissions(ACTOR, AGENT, true)).thenReturn(List.of());
    assertEquals("{\"operations\":[]}", handler.handle(source, capabilities).getResultJson());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(source, call(TURN, "user.show")).getErrorCode());
  }

  @Test
  void looksUpSameExecutionAndDispatchesOnlyForMatchingSourceAndTurn() {
    ExecutionCall request = call(TURN, "user.show");

    var result = operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), request);

    assertTrue(result.hasResultJson());
    assertEquals("{\"ok\":true}", result.getResultJson());
    verify(runtime).findActiveExecution(EXECUTION);

    var wrongSource = operations.handle(EnvironmentId.parse(nextId().toString()), request);
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, wrongSource.getErrorCode());

    var wrongTurn =
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), call(nextId(), "user.show"));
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
  void exposesOnlyThePublicBusinessDiagnosticAndOriginalKey() {
    UUID key = new UUID(0, 3);
    var handler =
        new ExecutionOperations(
            agents,
            lookup,
            List.of(
                new ExecutionOperations.Operation() {
                  @Override
                  public String name() {
                    return "thread.send";
                  }

                  @Override
                  public ExecutionResult execute(ExecutionRequest request) {
                    throw DomainException.conflict(
                        "TURN_HEAD_CHANGED",
                        "private diagnostic",
                        Map.of("credential", "private value"));
                  }
                }));
    var result =
        handler.handle(
            EnvironmentId.of(ENVIRONMENT),
            call(
                TURN,
                "thread.send",
                "42",
                "--key",
                key.toString(),
                "--confirmation",
                new UUID(0, 4).toString()));
    assertEquals(
        json.valueToTree(
            Map.of(
                "code", "HEAD_CHANGED",
                "outcome", "NOT_STARTED",
                "message", "The thread history head changed. Review the current branch head.",
                "key", key.toString())),
        json.readTree(result.getResultJson()));
  }

  @Test
  void anExistingUnresolvedCreationIsNotReportedAsNotStarted() {
    var result =
        ExecutionOperations.businessFailure(
            DomainException.conflict("CREATION_IN_PROGRESS", "private diagnostic"),
            List.of("--title", "--key", "--confirmation", new UUID(0, 4).toString()));
    assertEquals(
        json.valueToTree(
            Map.of(
                "code", "CREATION_IN_PROGRESS",
                "outcome", "UNKNOWN",
                "message",
                    "The original result could not be confirmed. Check it before resending.")),
        json.readTree(result.getResultJson()));
  }

  @Test
  void unreviewedConflictReasonDoesNotClaimNonExecutionOrExposeDetails() {
    var result =
        ExecutionOperations.businessFailure(
            DomainException.conflict("PRIVATE_REASON", "private diagnostic"), List.of());
    assertEquals(
        json.valueToTree(
            Map.of(
                "code", "CONFLICT",
                "outcome", "UNKNOWN",
                "message",
                    "The result could not be confirmed. Check the current state before resending.")),
        json.readTree(result.getResultJson()));
  }

  @Test
  void dispatchesControlInvocationIdToOperation() {
    var seen = new AtomicReference<ExecutionRequest>();
    var handler =
        new ExecutionOperations(
            agents,
            lookup,
            List.of(
                new ExecutionOperations.Operation() {
                  @Override
                  public String name() {
                    return "mcp.call";
                  }

                  @Override
                  public ExecutionResult execute(ExecutionRequest request) {
                    seen.set(request);
                    return ExecutionOperations.success(json, Map.of("ok", true));
                  }
                }));

    var transfer =
        PluginTransfer.newBuilder()
            .setOperationId(new UUID(0, 1).toString())
            .setPhase(PluginTransferPhase.PLUGIN_TRANSFER_STATUS)
            .build();
    var call =
        call(TURN, "mcp.call", "user:plugin", "--tool", "run").toBuilder()
            .setPluginTransfer(transfer)
            .build();
    handler.handle(EnvironmentId.of(ENVIRONMENT), "daemon-message-id", call);

    var request = seen.get();
    assertEquals("daemon-message-id", request.invocationId());
    assertEquals(EXECUTION, request.executionId());
    assertEquals(call.getArgsList(), request.args());
    assertEquals(transfer, request.transfer());
    assertTrue(request.authorized().getAsBoolean());
    when(agents.effectiveCliPermissions(ACTOR, AGENT, true)).thenReturn(List.of("READ"));
    assertFalse(request.authorized().getAsBoolean());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        handler.handle(EnvironmentId.of(ENVIRONMENT), call).getErrorCode());
    when(agents.effectiveCliPermissions(ACTOR, AGENT, true)).thenReturn(List.of("COLLABORATE"));
    when(runtime.findActiveExecution(EXECUTION)).thenReturn(Optional.empty());
    assertFalse(request.authorized().getAsBoolean());
  }

  @Test
  void unsupportedTransferDoesNotOverrideOperationOrIdentityErrors() {
    var source = EnvironmentId.of(ENVIRONMENT);
    var call =
        call(TURN, "user.show").toBuilder().setPluginTransfer(PluginTransfer.getDefaultInstance());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        operations.handle(source, call.build()).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.of(nextId()), call.build()).getErrorCode());
    call.clearExecution();
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(source, call.build()).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        operations.handle(source, call.setOperation("test.unregistered").build()).getErrorCode());
  }

  @Test
  void envExecReceiptUsesAuthenticatedSourceWithoutActiveExecutionLookup() {
    var observed = new AtomicReference<String>();
    var receiptOperations =
        new ExecutionOperations(
            agents,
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
                  public ExecutionResult execute(ExecutionRequest request) {
                    throw new AssertionError("receipt must use the receipt handler");
                  }

                  @Override
                  public ExecutionResult receipt(
                      EnvironmentId source,
                      Long sourceExecutionId,
                      Long controlId,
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

    var source = EnvironmentId.of(ENVIRONMENT);
    var receipt = call(TURN, "env.exec", "not-started", nextId().toString());
    var invalid = receipt.toBuilder().setPluginTransfer(PluginTransfer.getDefaultInstance());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        receiptOperations.handle(source, invalid.build()).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        receiptOperations.handle(source, invalid.clearExecution().build()).getErrorCode());
    assertNull(observed.get());
    var result = receiptOperations.handle(source, receipt);

    assertTrue(result.hasResultJson());
    assertEquals(ENVIRONMENT + ":" + EXECUTION + ":" + TURN + ":not-started", observed.get());
  }

  @ParameterizedTest
  @CsvSource({"EXEC,EXITED,17,exec", "COPY,NOT_STARTED,,file"})
  void statusKeepsFailureReceiptWhenGrantRevocationsFail(
      Kind kind, String outcome, Long exitCode, String stream) {
    var execution = lookup.find(EXECUTION).orElseThrow();
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    var grants = mock(RelayGrants.class);
    var service =
        new EnvironmentExecutionService(
            ledger,
            grants,
            json,
            access,
            Clock.systemUTC(),
            mock(EnvironmentRegistry.class),
            mock(PlatformTransactionManager.class));
    Long id = nextId();
    Long host = nextId();
    Long reader = kind == Kind.COPY ? nextId() : null;
    var instance = new UUID(0, 1);
    var key =
        EnvOperationKey.newBuilder()
            .setOperationId(id)
            .setKind(kind)
            .setSourceExecutionId(EXECUTION)
            .setControlId(TURN)
            .build();
    var reference = new EnvironmentExecutionService.Reference(id, null);
    when(ledger.visible(id))
        .thenReturn(
            Optional.of(
                new PostgresqlEnvOperationLedger.Operation(
                    key, ENVIRONMENT, reader, host, instance, null, null, "hash")));
    assertEquals(
        new EnvironmentExecutionService.Status(id, null, null),
        service.status(kind, execution, EXECUTION, reference));
    when(ledger.visible(id))
        .thenReturn(
            Optional.of(
                new PostgresqlEnvOperationLedger.Operation(
                    key, ENVIRONMENT, reader, host, instance, outcome, exitCode, "hash")));
    assertEquals(
        EnvironmentExecutionService.Rejection.FORBIDDEN,
        service.status(kind, execution, nextId(), reference));
    verifyNoInteractions(grants);

    var writer = mock(Daemon.class);
    when(writer.instanceId()).thenReturn(instance);
    when(grants.readyDaemon(host)).thenReturn(writer);
    doThrow(DomainException.unavailable("DAEMON_GRANT_UNAVAILABLE", "writer-detail-marker"))
        .when(grants)
        .revokeOperation(host, instance, EXECUTION, id, stream);
    var readerInstance = new UUID(0, 2);
    if (reader != null) {
      var daemon = mock(Daemon.class);
      when(daemon.instanceId()).thenReturn(readerInstance);
      when(daemon.environmentId()).thenReturn(reader);
      when(grants.readyDaemon(reader)).thenReturn(daemon);
      doThrow(DomainException.unavailable("DAEMON_GRANT_UNAVAILABLE", "reader-detail-marker"))
          .when(grants)
          .revokeOperation(reader, readerInstance, EXECUTION, id, stream);
    }
    var logger = (Logger) LoggerFactory.getLogger(EnvironmentExecutionService.class);
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      assertEquals(
          new EnvironmentExecutionService.Status(id, outcome, exitCode),
          service.status(kind, execution, EXECUTION, reference));
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
    var endpoints = new HashSet<String>();
    endpoints.add("environmentId=" + host);
    if (reader != null) {
      endpoints.add("environmentId=" + reader);
    }
    var warnings = logs.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    assertEquals(endpoints.size(), warnings.size());
    for (var warning : warnings) {
      assertTrue(warning.getThrowableProxy() == null);
      var message = warning.getFormattedMessage();
      assertFalse(message.contains("detail-marker"));
      var fields = List.of(message.split("\\s+"));
      assertTrue(fields.contains("operationId=" + id));
      assertTrue(fields.contains("reason=DAEMON_GRANT_UNAVAILABLE"));
      var environments =
          fields.stream().filter(field -> field.startsWith("environmentId=")).toList();
      assertEquals(1, environments.size());
      assertTrue(endpoints.remove(environments.getFirst()));
    }
    verify(grants).revokeOperation(host, instance, EXECUTION, id, stream);
    if (reader != null) {
      verify(grants).revokeOperation(reader, readerInstance, EXECUTION, id, stream);
    }
  }

  @Test
  void replayReturnsOriginalOperationIdWithoutIssuingAnotherGrant() {
    Long target = nextId();
    long operationId = 9_007_199_254_740_993L;
    UUID requestKey = new UUID(0, 1);
    var args = List.of("start", requestKey.toString(), target.toString(), CWD);
    var execution = lookup.find(EXECUTION).orElseThrow();
    var ledger = mock(PostgresqlEnvOperationLedger.class);
    var grants = mock(RelayGrants.class);
    var registry = mock(EnvironmentRegistry.class);
    var registered = mock(PostgresqlEnvOperationLedger.Operation.class);
    when(registered.key())
        .thenReturn(
            EnvOperationKey.newBuilder().setOperationId(operationId).setKind(Kind.EXEC).build());
    when(registered.matches(Kind.EXEC, EXECUTION, ENVIRONMENT, TURN)).thenReturn(true);
    when(registered.requestHash())
        .thenReturn(
            Sha256.hex(json.writeValueAsBytes(List.of("EXEC", List.of(target.toString(), CWD)))));
    when(ledger.findByRequest(EXECUTION, requestKey)).thenReturn(Optional.of(registered));
    when(ledger.visible(operationId)).thenReturn(Optional.of(registered));
    when(access.canUseEnv(ACTOR, target, SPACE)).thenReturn(true);
    var op =
        new ExecutionEnvironmentExec(
            new EnvironmentExecutionService(
                ledger,
                grants,
                json,
                access,
                Clock.systemUTC(),
                registry,
                mock(PlatformTransactionManager.class)),
            json);

    var replay =
        json.readTree(
            op.execute(new ExecutionRequest(execution, EXECUTION, args, null, null, () -> true))
                .getResultJson());
    assertTrue(replay.path("operationId").isString());
    assertEquals(Long.toString(operationId), replay.path("operationId").asString());
    assertEquals("PENDING", replay.path("status").asString());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        op.execute(
                new ExecutionRequest(
                    execution,
                    EXECUTION,
                    List.of("start", requestKey.toString(), target.toString(), "/changed"),
                    null,
                    null,
                    () -> true))
            .getErrorCode());
    when(ledger.visible(operationId)).thenReturn(Optional.empty());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        op.execute(new ExecutionRequest(execution, EXECUTION, args, null, null, () -> true))
            .getErrorCode());
    verifyNoInteractions(grants, registry);
  }

  @Test
  void actorLosingVisibilityOnTheNextLookupIsDenied() {
    when(access.visiblePlacement(ACTOR, SESSION))
        .thenReturn(Optional.of(new Placement(SPACE, ENVIRONMENT, CWD)), Optional.empty());
    ExecutionCall request = call(TURN, "user.show");

    assertTrue(
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), request).hasResultJson());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), request).getErrorCode());
  }

  @Test
  void rejectsUnavailableOperationsAndInvalidArgumentsAfterAuthorization() {
    ExecutionCall unavailable = call(TURN, "test.unregistered");
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), unavailable).getErrorCode());

    ExecutionCall invalid = call(TURN, "user.show", "unexpected");
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        operations.handle(EnvironmentId.parse(ENVIRONMENT.toString()), invalid).getErrorCode());
  }

  private static ActiveExecution activeExecution() {
    var identity =
        new TurnIdentity(
            TURN,
            ACTOR,
            SPACE,
            new TurnIdentity.AgentRef(AGENT, AGENT_OWNER, "builtin"),
            new TurnIdentity.Placement(ENVIRONMENT, ACTOR, CWD),
            List.of());
    return new ActiveExecution(
        identity, SESSION, ROOT, EnvironmentId.parse(ENVIRONMENT.toString()));
  }

  private static ExecutionCall call(Long turn, String operation, String... args) {
    return ExecutionCall.newBuilder()
        .setExecution(
            ExecutionIdentity.newBuilder().setExecutionId(EXECUTION).setControlId(turn).setCwd(CWD))
        .setOperation(operation)
        .addAllArgs(List.of(args))
        .build();
  }
}
