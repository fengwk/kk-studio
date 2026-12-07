package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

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
            .setSettings(
                Settings.newBuilder()
                    .setResourceBudgets(
                        ResourceBudgets.newBuilder()
                            .setTemporaryResourceTtlSeconds(3600)
                            .setTemporaryResourceCleanupIntervalSeconds(60)))
            .build());

    // Proto3's unspecified and forward-unknown enum values are both invalid wire message types.
    assertRejected(
        "messageType must be a known non-unspecified value", Envelope.getDefaultInstance());
    Envelope unknownType = Envelope.newBuilder().setMessageTypeValue(999).build();
    assertRejected("messageType must be a known non-unspecified value", unknownType);
  }

  @Test
  void rejectsSettingsWithMissingOrOutOfRangeResourceBudgets() {
    // Budget presence and positive-value bounds are required independently.
    assertRejected(
        "settings.resourceBudgets is required",
        envelope(MessageType.SETTINGS).setSettings(Settings.getDefaultInstance()).build());

    ResourceBudgets zeroTtl =
        ResourceBudgets.newBuilder()
            .setTemporaryResourceTtlSeconds(0)
            .setTemporaryResourceCleanupIntervalSeconds(60)
            .build();
    assertRejected(
        "settings.resourceBudgets.temporaryResourceTtlSeconds must be present and in 1.."
            + Long.MAX_VALUE,
        envelope(MessageType.SETTINGS)
            .setSettings(Settings.newBuilder().setResourceBudgets(zeroTtl))
            .build());

    ResourceBudgets missingCleanupInterval =
        ResourceBudgets.newBuilder().setTemporaryResourceTtlSeconds(3600).build();
    assertRejected(
        "settings.resourceBudgets.temporaryResourceCleanupIntervalSeconds must be present and in 1.."
            + Long.MAX_VALUE,
        envelope(MessageType.SETTINGS)
            .setSettings(Settings.newBuilder().setResourceBudgets(missingCleanupInterval))
            .build());
  }

  @Test
  void rejectsUnknownHostEnumAndInvalidLocalAgentConcurrencyBound() {
    // Unknown enum integers must not silently become a usable host platform.
    Ready ready =
        Ready.newBuilder()
            .setDaemonVersion("1.2.3")
            .setHostInfo(HostInfo.newBuilder().setOperatingSystemValue(999))
            .build();
    assertRejected(
        "ready.hostInfo.operatingSystem is required",
        envelope(MessageType.READY).setReady(ready).build());

    // Editable runtime limits stay within the same bound as the configuration contract.
    DaemonConfiguration config =
        DaemonConfiguration.newBuilder()
            .setBashExecutable("/usr/bin/bash")
            .setLocalAgent(LocalAgentConfiguration.newBuilder().setMaxConcurrentSessions(129))
            .build();
    assertRejected(
        "environmentConfig.version must be present and in 0.." + Long.MAX_VALUE,
        envelope(MessageType.ENVIRONMENT_CONFIG)
            .setEnvironmentConfig(EnvironmentConfig.newBuilder().setConfig(config))
            .build());

    EnvironmentConfig environmentConfig =
        EnvironmentConfig.newBuilder().setVersion(1).setConfig(config).build();
    assertRejected(
        "environmentConfig.config.localAgent.maxConcurrentSessions must be in 1..128",
        envelope(MessageType.ENVIRONMENT_CONFIG).setEnvironmentConfig(environmentConfig).build());
  }

  private static LocalTurnControl.Builder localAction() {
    return LocalTurnControl.newBuilder().setTurnId("turn-a").setRequestId("request-a");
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
                .setNativeCommand(LocalNativeCommand.newBuilder().setExecutionId("exec-a"))
                .build()));

    LocalLaunchAuthorization invalidTimestamp =
        LocalLaunchAuthorization.newBuilder()
            .setExecutionId("exec-a")
            .setDaemonInstanceId("daemon-a")
            .setRouteGeneration("route-a")
            .setIssuedAtMillis(0)
            .build();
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
                        .setExecutionId("exec-a")
                        .setInput("x".repeat(65537)))
                .build()));

    // Unknown enum numbers must be rejected even when correlation identifiers are present.
    LocalTurnResult unknownState =
        LocalTurnResult.newBuilder()
            .setTurnId("turn-a")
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
