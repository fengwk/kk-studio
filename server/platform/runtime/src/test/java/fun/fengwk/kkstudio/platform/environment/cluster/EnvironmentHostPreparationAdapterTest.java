package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.LocalRuntimeIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalSkillsResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.DirectoryUse;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

class EnvironmentHostPreparationAdapterTest {
  private static final HostStamp STAMP =
      new HostStamp(EnvironmentId.of(UUID.randomUUID()), UUID.randomUUID());
  private static final String CWD = "/host/work space";
  private final EnvironmentDaemonServer daemons = mock(EnvironmentDaemonServer.class);
  private final EnvironmentHostRoutes routes = mock(EnvironmentHostRoutes.class);
  private final EnvironmentCapabilityExecutionHandle handle =
      mock(EnvironmentCapabilityExecutionHandle.class);
  private final EnvironmentHostPreparationAdapter adapter =
      new EnvironmentHostPreparationAdapter(
          daemons, routes, new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT));

  @Test
  void sessionProbeUsesStructuredKindAndDoesNotTrustFileContents() {
    dispatch(
        invocation -> {
          EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
          assertEquals(EnvironmentCapabilityIds.FS_READ, request.descriptor().id());
          assertEquals(Duration.ofSeconds(15), request.timeout());
          assertEquals("720P", request.imageInputTier());
          assertEquals(
              JsonValues.readTree("{\"path\":\"/host/work space\",\"limit\":1}"),
              JsonValues.readTree(request.call().argumentsJson()));
          ((EnvironmentCapabilityExecutionListener) invocation.getArgument(3))
              .onComplete(result(request, false, "{\"kind\":\"file\"}", "kind: directory"));
          return handle;
        });
    assertFalse(adapter.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE));
    reply(false, "{\"kind\":\"directory\"}", "ignored listing");
    assertTrue(adapter.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE));
  }

  @Test
  void forkProbeUsesBoundedEmptyPageAndRejectsFileRange() {
    when(routes.operatingSystem(STAMP)).thenReturn(DaemonOperatingSystem.LINUX);
    dispatch(
        invocation -> {
          EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
          assertEquals(EnvironmentCapabilityIds.FS_READ, request.descriptor().id());
          assertEquals(Duration.ofSeconds(10), request.timeout());
          assertEquals("1080P", request.imageInputTier());
          assertEquals(
              JsonValues.readTree(
                  "{\"path\":\"/host/work space\",\"offset\":2147483647,\"limit\":1}"),
              JsonValues.readTree(request.call().argumentsJson()));
          ((EnvironmentCapabilityExecutionListener) invocation.getArgument(3))
              .onComplete(
                  result(
                      request,
                      false,
                      "{}",
                      "path: /host/work space\nkind: directory\n\n[Showing 0 entries of 3.]"));
          return handle;
        });
    assertTrue(adapter.directory(STAMP, CWD, DirectoryUse.FORK));
    reply(false, "{}", "path: /host/work space\nrange: empty\n\nkind: directory\n");
    assertFalse(adapter.directory(STAMP, CWD, DirectoryUse.FORK));
  }

  @Test
  void onlyRecognizedDirectoryErrorsAreNegativeEvidence() {
    for (String code : List.of("NOT_FOUND", "INVALID_ARGUMENT")) {
      reply(true, "{\"code\":\"" + code + "\"}", "private diagnostic");
      assertFalse(adapter.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE));
    }
    reply(true, "{\"code\":\"PERMISSION_DENIED\"}", "private diagnostic");
    assertDirectoryFailure("HOST_CWD_PROBE_FAILED");
    reply(true, "[]", "private diagnostic");
    assertDirectoryFailure(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE);
    dispatch(
        invocation -> {
          ((EnvironmentCapabilityExecutionListener) invocation.getArgument(3))
              .onComplete(
                  new EnvironmentCapabilityResult(
                      "different-call",
                      List.of(new TextResultContent("kind: directory")),
                      false,
                      "{}"));
          return handle;
        });
    assertDirectoryFailure(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE);
  }

  @Test
  void timeoutAndInterruptionTerminateTheExactProbe() {
    dispatch(invocation -> handle);
    assertDirectoryFailure(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE);
    verify(handle).terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);

    Thread.currentThread().interrupt();
    try {
      assertDirectoryFailure(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    verify(handle).terminate(EnvironmentCapabilityTerminationCause.CANCELLED);
  }

  @Test
  void sendsBuiltinAgentsPathsAsARequiredCapabilityArgument() {
    List<String> paths = List.of("~/.agents/AGENTS.md", "/work/AGENTS.md");
    dispatch(
        invocation -> {
          EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
          assertEquals(EnvironmentCapabilityIds.AGENT_CONTEXT, request.descriptor().id());
          assertEquals(
              JsonValues.readTree(
                  "{\"cwd\":\"/host/work space\",\"skillsOnly\":false,\"skillNames\":[\"review\"],"
                      + "\"builtinAgentsMdPaths\":[\"~/.agents/AGENTS.md\",\"/work/AGENTS.md\"]}"),
              JsonValues.readTree(request.call().argumentsJson()));
          ((EnvironmentCapabilityExecutionListener) invocation.getArgument(3))
              .onComplete(
                  result(
                      request, false, "{\"skills\":[],\"rules\":[],\"missingSkillNames\":[]}", ""));
          return handle;
        });

    assertEquals(
        HostAgentContext.EMPTY, adapter.agentContext(STAMP, CWD, List.of("review"), paths, false));
  }

  @Test
  void sendsEmptyBuiltinAgentsPathsToDisableRuleLoading() {
    dispatch(
        invocation -> {
          EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
          assertEquals(
              JsonValues.readTree(
                  "{\"cwd\":\"/host/work space\",\"skillsOnly\":false,\"skillNames\":[],"
                      + "\"builtinAgentsMdPaths\":[]}"),
              JsonValues.readTree(request.call().argumentsJson()));
          ((EnvironmentCapabilityExecutionListener) invocation.getArgument(3))
              .onComplete(
                  result(
                      request, false, "{\"skills\":[],\"rules\":[],\"missingSkillNames\":[]}", ""));
          return handle;
        });

    assertEquals(
        HostAgentContext.EMPTY, adapter.agentContext(STAMP, CWD, List.of(), List.of(), false));
  }

  @Test
  void localProbeBusyIsNotAnUnsupportedRuntime() {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    when(client.exchange(any(), any())).thenThrow(new EnvironmentCapabilityBusyException("busy"));
    var failure = assertThrows(DomainException.class, () -> adapter.runtime(STAMP, "claude"));
    assertEquals(EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE, failure.reason());
  }

  @Test
  void localModelsUsesTurnlessRequestAndBoundedDaemonTimeout() throws Exception {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    var result = LocalModelList.newBuilder().setKind(LocalModelList.Kind.OK).build();
    when(client.exchange(any(), any()))
        .thenAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              assertEquals(Duration.ofSeconds(15), invocation.getArgument(1));
              assertTrue(request.getRunId().isEmpty());
              assertTrue(request.hasListModels());
              assertEquals("claude", request.getListModels().getRuntime());
              assertEquals(CWD, request.getListModels().getCwd());
              return CompletableFuture.completedFuture(
                  LocalTurnResult.newBuilder()
                      .setRequestId(request.getRequestId())
                      .setModels(result)
                      .build());
            });

    assertEquals(result, adapter.localModels(STAMP, "claude", CWD));
  }

  @Test
  void localSkillsUsesCorrelatedControlAndReturnsJson() {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    when(client.exchange(any(), any()))
        .thenAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              assertEquals(Duration.ofSeconds(30), invocation.getArgument(1));
              assertTrue(request.hasSkills());
              assertEquals("{\"action\":\"list\"}", request.getSkills().getRequestJson());
              assertFalse(request.getRunId().isEmpty());
              assertFalse(request.getRequestId().isEmpty());
              return CompletableFuture.completedFuture(
                  LocalTurnResult.newBuilder()
                      .setRunId(request.getRunId())
                      .setRequestId(request.getRequestId())
                      .setSkills(LocalSkillsResult.newBuilder().setResultJson("{\"items\":[]}"))
                      .build());
            });

    assertEquals(
        "{\"items\":[]}",
        adapter.executeSkills(STAMP, "{\"action\":\"list\"}", Duration.ofSeconds(30)));
  }

  @Test
  void localSkillsUsesWriteBudgetForMutations() {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    when(client.exchange(any(), any()))
        .thenAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              assertEquals(Duration.ofSeconds(120), invocation.getArgument(1));
              return CompletableFuture.completedFuture(
                  LocalTurnResult.newBuilder()
                      .setRunId(request.getRunId())
                      .setRequestId(request.getRequestId())
                      .setSkills(LocalSkillsResult.newBuilder().setResultJson("{\"items\":[]}"))
                      .build());
            });

    assertEquals(
        "{\"items\":[]}",
        adapter.executeSkills(STAMP, "{\"action\":\"update\"}", Duration.ofSeconds(120)));
  }

  @Test
  void localSkillsMapsExplicitFailures() {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    when(client.exchange(any(), any()))
        .thenAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              return CompletableFuture.completedFuture(
                  LocalTurnResult.newBuilder()
                      .setRunId(request.getRunId())
                      .setRequestId(request.getRequestId())
                      .setSkills(
                          LocalSkillsResult.newBuilder()
                              .setErrorCode("source_changed")
                              .setErrorMessage("branch moved"))
                      .build());
            });

    var failure =
        assertThrows(
            DomainException.class,
            () -> adapter.executeSkills(STAMP, "{\"action\":\"update\"}", Duration.ofSeconds(120)));
    assertEquals("SOURCE_CHANGED", failure.reason());
    assertEquals("branch moved", failure.getMessage());
    assertEquals(DomainErrorCode.CONFLICT, failure.code());

    doAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              return CompletableFuture.completedFuture(
                  LocalTurnResult.newBuilder()
                      .setRunId(request.getRunId())
                      .setRequestId(request.getRequestId())
                      .setErrorCode("INVALID_REQUEST")
                      .build());
            })
        .when(client)
        .exchange(any(), any());
    var invalid =
        assertThrows(
            DomainException.class,
            () -> adapter.executeSkills(STAMP, "{\"action\":\"bad\"}", Duration.ofSeconds(30)));
    assertEquals(DomainErrorCode.VALIDATION, invalid.code());

    doReturn(CompletableFuture.failedFuture(new TimeoutException("timed out")))
        .when(client)
        .exchange(any(), any());
    var timedOut =
        assertThrows(
            DomainException.class,
            () -> adapter.executeSkills(STAMP, "{\"action\":\"list\"}", Duration.ofSeconds(30)));
    assertEquals("SKILLS_TIMEOUT", timedOut.reason());

    var timeout = EnvironmentHostPreparationAdapter.skillsFailure("SOURCE_TIMEOUT", "timed out");
    assertEquals(DomainErrorCode.UNAVAILABLE, timeout.code());
    assertEquals("SOURCE_TIMEOUT", timeout.reason());
    var internal =
        EnvironmentHostPreparationAdapter.skillsFailure("INTERNAL", "Skills operation failed");
    assertEquals(DomainErrorCode.UPSTREAM_FAILED, internal.code());
    var notFound = EnvironmentHostPreparationAdapter.skillsFailure("SKILL_NOT_FOUND", "missing");
    assertEquals(DomainErrorCode.NOT_FOUND, notFound.code());
  }

  @Test
  void localRuntimesProbesFullCatalogInOneRequest() {
    var client = mock(EnvironmentLocalTurnClient.class);
    var current =
        new LocalTurnRouteIdentity(
            STAMP.environmentId().value(), STAMP.daemonInstanceId().toString(), UUID.randomUUID());
    when(daemons.localTurn(STAMP.environmentId().value())).thenReturn(Optional.of(client));
    when(client.routeIdentity()).thenReturn(current);
    when(client.exchange(any(), any()))
        .thenAnswer(
            invocation -> {
              LocalTurnControl request = invocation.getArgument(0);
              assertEquals(Duration.ofSeconds(15), invocation.getArgument(1));
              assertTrue(request.hasProbe());
              List<String> runtimes = request.getProbe().getRuntimesList();
              assertEquals(LocalRuntimeIds.ALL, runtimes);
              var response =
                  LocalTurnResult.newBuilder()
                      .setRunId(request.getRunId())
                      .setRequestId(request.getRequestId());
              for (String runtime : runtimes) {
                boolean installed = runtime.equals("claude");
                response.addCapabilities(
                    LocalRuntimeCapability.newBuilder()
                        .setRuntime(runtime)
                        .setVersion(installed ? "2.1.0" : "")
                        .setInstalled(installed)
                        .setSupported(installed)
                        .setNativeAgent(installed));
              }
              return CompletableFuture.completedFuture(response.build());
            });

    List<EnvironmentLocalRuntimeDTO> result = adapter.localRuntimes(STAMP);

    verify(client).exchange(any(), eq(Duration.ofSeconds(15)));
    assertEquals(LocalRuntimeIds.ALL.size(), result.size());
    assertEquals(
        new EnvironmentLocalRuntimeDTO("claude", "2.1.0", true, true, true, null),
        result.getFirst());
    assertEquals(
        new EnvironmentLocalRuntimeDTO("qoder", "", false, false, false, null), result.getLast());
  }

  private void assertDirectoryFailure(String reason) {
    var failure =
        assertThrows(
            DomainException.class,
            () -> adapter.directory(STAMP, CWD, DirectoryUse.SESSION_CREATE));
    assertEquals(reason, failure.reason());
  }

  private void reply(boolean error, String details, String text) {
    dispatch(
        invocation -> {
          ((EnvironmentCapabilityExecutionListener) invocation.getArgument(3))
              .onComplete(result(invocation.getArgument(2), error, details, text));
          return handle;
        });
  }

  private void dispatch(Answer<EnvironmentCapabilityExecutionHandle> answer) {
    when(daemons.invokeOnReadyInstance(
            eq(STAMP.environmentId()), eq(STAMP.daemonInstanceId()), any(), any()))
        .thenAnswer(answer);
  }

  private static EnvironmentCapabilityResult result(
      EnvironmentCapabilityExecutionRequest request, boolean error, String details, String text) {
    return new EnvironmentCapabilityResult(
        request.call().id(), List.of(new TextResultContent(text)), error, details);
  }
}
