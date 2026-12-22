package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.List;

/** Rejection cases pin the protocol validator's concrete errors for malformed messages. */
class ControlProtocolValidatorRejectionTest {

  private static final String ENVIRONMENT_ID = ControlProtocolFixtures.ENVIRONMENT_ID;

  private static Envelope.Builder envelope(MessageType type) {
    return Envelope.newBuilder().setMessageType(type).setEnvironmentId(ENVIRONMENT_ID);
  }

  private static void assertRejected(String expectedMessage, Envelope envelope) {
    ControlProtocolException error =
        assertThrows(
            ControlProtocolException.class, () -> ControlProtocolValidator.validate(envelope));
    assertEquals(expectedMessage, error.getMessage());
  }

  private static Envelope localTurnControl(LocalTurnControl control) {
    return envelope(MessageType.LOCAL_TURN_CONTROL).setLocalTurnControl(control).build();
  }

  // Settlement IDs must be a unique subset of the canonical operation IDs in the query.
  @Test
  void rejectsInvalidSettlementSubset() {
    String id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    var query =
        EnvOperationReceiptQuery.newBuilder()
            .setRequestId(id)
            .addOperations(
                EnvOperationKey.newBuilder()
                    .setKind(EnvOperationKey.Kind.EXEC)
                    .setOperationId(id)
                    .setSourceExecutionId(id)
                    .setTurnId(id));
    var envelope = envelope(MessageType.ENV_OPERATION_RECEIPT_QUERY);
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(envelope.setEnvOperationReceiptQuery(query).build()));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope.setEnvOperationReceiptQuery(query.addSettleOperationIds(id)).build()));
    String error = "invalid or duplicate env operation settle ID";
    assertRejected(
        error, envelope.setEnvOperationReceiptQuery(query.addSettleOperationIds(id)).build());
    assertRejected(
        error,
        envelope
            .setEnvOperationReceiptQuery(
                query
                    .clearSettleOperationIds()
                    .addSettleOperationIds("AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"))
            .build());
    assertRejected(
        error,
        envelope
            .setEnvOperationReceiptQuery(
                query
                    .clearSettleOperationIds()
                    .addSettleOperationIds("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"))
            .build());
  }

  @Test
  void rejectsMissingEnvelopeScopePayloadAndUnknownMessageType() {
    // Bound messages require an environment scope before the payload is inspected.
    Envelope missingEnvironmentId =
        Envelope.newBuilder()
            .setMessageType(MessageType.SETTINGS)
            .setSettings(Settings.getDefaultInstance())
            .build();
    assertRejected("environmentId is required", missingEnvironmentId);

    // A known message type cannot be paired with a different or absent payload.
    assertRejected(
        "SETTINGS envelope must carry the matching payload",
        envelope(MessageType.SETTINGS).build());
    assertRejected(
        "SETTINGS must not declare invocationId",
        envelope(MessageType.SETTINGS)
            .setInvocationId(ControlProtocolFixtures.INVOCATION_ID)
            .setSettings(Settings.getDefaultInstance())
            .build());

    // Proto3's unspecified and forward-unknown enum values are both invalid wire message types.
    assertRejected(
        "messageType must be a known non-unspecified value", Envelope.getDefaultInstance());
    Envelope unknownType = Envelope.newBuilder().setMessageTypeValue(999).build();
    assertRejected("messageType must be a known non-unspecified value", unknownType);
  }

  @Test
  void rejectsUnknownHostEnumAndInvalidFoundationConfiguration() {
    Ready ready =
        Ready.newBuilder()
            .setDaemonVersion("1.2.3")
            .setHostInfo(HostInfo.newBuilder().setOperatingSystemValue(999))
            .build();
    assertRejected(
        "ready.hostInfo.operatingSystem is required",
        envelope(MessageType.READY).setReady(ready).build());

    DaemonConfiguration config =
        DaemonConfiguration.newBuilder().setBashExecutable("/usr/bin/bash").build();
    assertRejected(
        "environmentConfig.version must be present and in 0.." + Long.MAX_VALUE,
        envelope(MessageType.ENVIRONMENT_CONFIG)
            .setEnvironmentConfig(EnvironmentConfig.newBuilder().setConfig(config))
            .build());

    EnvironmentConfig environmentConfig =
        EnvironmentConfig.newBuilder()
            .setVersion(1)
            .setConfig(DaemonConfiguration.newBuilder().setProxyUrl("https://127.0.0.1:7890"))
            .build();
    assertRejected(
        "environmentConfig.config.proxyUrl must be an http://host:port proxy origin without userinfo, path, query or fragment",
        envelope(MessageType.ENVIRONMENT_CONFIG).setEnvironmentConfig(environmentConfig).build());
  }

  private static LocalTurnControl.Builder localAction() {
    return LocalTurnControl.newBuilder().setRunId("turn-a").setRequestId("request-a");
  }

  @Test
  void listModelsAllowsNoRunIdButRequiresAnAbsoluteCwd() {
    LocalTurnControl valid =
        LocalTurnControl.newBuilder()
            .setRequestId("request-a")
            .setListModels(LocalModelQuery.newBuilder().setRuntime("claude").setCwd("/work"))
            .build();
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(localTurnControl(valid)));

    assertRejected(
        "localTurnControl.listModels must not declare runId",
        localTurnControl(valid.toBuilder().setRunId("turn-a").build()));
    assertRejected(
        "localTurnControl.listModels.cwd must be an absolute path",
        localTurnControl(
            valid.toBuilder()
                .setListModels(LocalModelQuery.newBuilder().setRuntime("claude").setCwd("relative"))
                .build()));
  }

  @Test
  void listModelsResultMayOmitRunIdAndMustNotCarryOne() {
    LocalTurnResult valid =
        LocalTurnResult.newBuilder()
            .setRequestId("request-a")
            .setModels(LocalModelList.newBuilder().setKind(LocalModelList.Kind.OK))
            .build();
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope(MessageType.LOCAL_TURN_RESULT).setLocalTurnResult(valid).build()));

    LocalTurnResult withTurnId = valid.toBuilder().setRunId("turn-a").build();
    assertRejected(
        "localTurnResult must not declare runId for query result",
        envelope(MessageType.LOCAL_TURN_RESULT).setLocalTurnResult(withTurnId).build());
    assertRejected(
        "localTurnResult.models.kind must be recognized",
        envelope(MessageType.LOCAL_TURN_RESULT)
            .setLocalTurnResult(
                valid.toBuilder().setModels(LocalModelList.getDefaultInstance()).build())
            .build());
  }

  @Test
  void localTurnErrorsAllowBothTurnAndQueryCorrelation() {
    var failure = LocalTurnResult.newBuilder().setRequestId("request-a").setErrorCode("BUSY");
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope(MessageType.LOCAL_TURN_RESULT).setLocalTurnResult(failure).build()));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope(MessageType.LOCAL_TURN_RESULT)
                    .setLocalTurnResult(failure.setRunId("turn-a"))
                    .build()));
  }

  @Test
  void rejectsMissingLocalTurnActionFieldsAndInvalidAuthorizationTimestamp() {
    // START and ATTACH need a plan/authorization before the agent can act on the request.
    assertRejected(
        "localTurnControl.start.plan is required",
        localTurnControl(localAction().setStart(LocalTurnStart.getDefaultInstance()).build()));
    assertRejected(
        "localTurnControl.start.authorization is required",
        localTurnControl(
            localAction()
                .setStart(LocalTurnStart.newBuilder().setPlan(LocalTurnPlan.getDefaultInstance()))
                .build()));
    assertRejected(
        "localTurnControl.attach.authorization is required",
        localTurnControl(
            localAction()
                .setAttach(LocalTurnAttach.newBuilder().setStreamEpoch("epoch-a"))
                .build()));

    // Every action requires its identifying fields; an authorization timestamp must be positive.
    assertRejected(
        "localTurnControl.abort.executionId must not be blank",
        localTurnControl(localAction().setAbort(LocalTurnAbort.getDefaultInstance()).build()));
    assertRejected(
        "localTurnControl.steer.executionId must not be blank",
        localTurnControl(localAction().setSteer(LocalTurnSteer.getDefaultInstance()).build()));
    assertRejected(
        "localTurnControl.nativeCommand.executionId must not be blank",
        localTurnControl(
            localAction().setNativeCommand(LocalNativeCommand.getDefaultInstance()).build()));
    assertRejected(
        "localTurnControl.nativeCommand.name must not be blank",
        localTurnControl(
            localAction()
                .setNativeCommand(
                    LocalNativeCommand.newBuilder()
                        .setExecutionId("55555555-5555-4555-8555-555555555555"))
                .build()));

    LocalLaunchAuthorization invalidTimestamp =
        LocalLaunchAuthorization.newBuilder()
            .setTurnId("66666666-6666-4666-8666-666666666666")
            .setExecutionId("55555555-5555-4555-8555-555555555555")
            .setDaemonInstanceId("33333333-3333-4333-8333-333333333333")
            .setRouteGeneration("44444444-4444-4444-8444-444444444444")
            .setIssuedAtMillis(0)
            .build();
    for (String turnId : List.of("", "not-a-uuid", "66666666-6666-4666-8666-66666666666A")) {
      assertRejected(
          "localTurnControl.start.authorization.turnId must be a canonical lowercase UUID",
          localTurnControl(
              localAction()
                  .setStart(
                      LocalTurnStart.newBuilder()
                          .setPlan(LocalTurnPlan.getDefaultInstance())
                          .setAuthorization(
                              invalidTimestamp.toBuilder().setIssuedAtMillis(1).setTurnId(turnId)))
                  .build()));
    }
    assertRejected(
        "localTurnControl.start.authorization.issuedAtMillis must be positive",
        localTurnControl(
            localAction()
                .setStart(
                    LocalTurnStart.newBuilder()
                        .setPlan(LocalTurnPlan.getDefaultInstance())
                        .setAuthorization(invalidTimestamp))
                .build()));
  }

  @Test
  void rejectsExecutionIdentityWithRelativeCwd() {
    Envelope invoke = ControlProtocolFixtures.invokeEnvelope();
    Invoke scoped =
        invoke.getInvoke().toBuilder()
            .setCapabilityId("process.exec")
            .clearExpectedFile()
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(ControlProtocolFixtures.EXECUTION_ID)
                    .setTurnId(ControlProtocolFixtures.TURN_ID)
                    .setCwd("relative/project"))
            .build();

    assertRejected(
        "invoke.execution.cwd must be an absolute path",
        invoke.toBuilder().setInvoke(scoped).build());
  }

  @Test
  void rejectsOversizedSteerInputAndUnknownLocalTurnResultEnum() {
    // The execution id is valid so the oversized input exercises the intended bounded field.
    assertRejected(
        "localTurnControl.steer.input exceeds 65536 characters",
        localTurnControl(
            localAction()
                .setSteer(
                    LocalTurnSteer.newBuilder()
                        .setExecutionId("55555555-5555-4555-8555-555555555555")
                        .setInput("x".repeat(65537)))
                .build()));

    // Unknown enum numbers must be rejected even when correlation identifiers are present.
    LocalTurnResult unknownState =
        LocalTurnResult.newBuilder()
            .setRunId("turn-a")
            .setRequestId("request-a")
            .setStateValue(999)
            .build();
    assertRejected(
        "localTurnResult contains an unknown enum value",
        envelope(MessageType.LOCAL_TURN_RESULT).setLocalTurnResult(unknownState).build());
  }

  @Test
  void rejectsMissingEnvironmentConfigurationAndRuntimeSnapshotFields() {
    // A versioned configuration envelope still needs the actual daemon configuration.
    assertRejected(
        "environmentConfig.config is required",
        envelope(MessageType.ENVIRONMENT_CONFIG)
            .setEnvironmentConfig(EnvironmentConfig.newBuilder().setVersion(1))
            .build());

    // Runtime status requires both a snapshot and its status body after a positive revision.
    assertRejected(
        "runtimeStatus.runtimeStatus is required",
        envelope(MessageType.RUNTIME_STATUS)
            .setRuntimeStatus(RuntimeStatus.getDefaultInstance())
            .build());
    assertRejected(
        "runtimeStatus.status is required",
        envelope(MessageType.RUNTIME_STATUS)
            .setRuntimeStatus(
                RuntimeStatus.newBuilder()
                    .setRuntimeStatus(RuntimeSnapshot.newBuilder().setRevision(1)))
            .build());
  }

  @Test
  void rejectsInvalidInvocationCombinationAndUnspecifiedUpdatePhase() {
    // Execution identity is only meaningful for process.exec, even when each field is valid.
    Envelope invoke = ControlProtocolFixtures.invokeEnvelope();
    Invoke invalidCombination =
        invoke.getInvoke().toBuilder()
            .setCapabilityId("env.list")
            .clearExpectedFile()
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(ControlProtocolFixtures.EXECUTION_ID)
                    .setTurnId(ControlProtocolFixtures.TURN_ID)
                    .setCwd(ControlProtocolFixtures.CWD))
            .build();
    assertRejected(
        "invoke.execution is only valid for process.exec",
        invoke.toBuilder().setInvoke(invalidCombination).build());

    // A result with an operation id still needs a recognized lifecycle phase.
    UpdateResult unknownPhase =
        UpdateResult.newBuilder().setOperationId("operation").setPhaseValue(999).build();
    assertRejected(
        "updateResult.phase is required",
        envelope(MessageType.UPDATE_RESULT).setUpdateResult(unknownPhase).build());
  }
}
