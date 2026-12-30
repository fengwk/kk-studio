package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.job.JobOperations;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.harness.tool.builtin.environment.EnvironmentCapabilityTool;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonInstanceMismatchException;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

class EnvironmentHostWorkspaceAdapterTest {

  private static final HostStamp STAMP =
      new HostStamp(EnvironmentId.of(TestIds.id(18)), UUID.randomUUID());
  private static final Long SESSION = TestIds.id(147);
  private static final Long THREAD = TestIds.id(148);
  private static final UUID OPERATION = UUID.fromString("99999999-8888-4777-8666-555555555555");
  private static final UUID TICKET = UUID.fromString("aaaaaaaa-6666-4555-8444-333333333333");
  private static final String COMMIT_A = "a".repeat(40);
  private static final String COMMIT_B = "b".repeat(40);
  private static final String DIR = "/root/sessions/a/threads/b";
  private static final HostWorkspace.Target TARGET =
      new HostWorkspace.Target(STAMP, SESSION, THREAD);

  private final EnvironmentDaemonServer daemons = mock(EnvironmentDaemonServer.class);
  private final EnvironmentCapabilityExecutionHandle handle =
      mock(EnvironmentCapabilityExecutionHandle.class);
  private final EnvironmentHostWorkspaceAdapter adapter =
      new EnvironmentHostWorkspaceAdapter(daemons);
  private final AtomicReference<EnvironmentCapabilityExecutionRequest> lastRequest =
      new AtomicReference<>();

  @Test
  void executesCheckoutSnapshotAndRebuildWithBoundedArgumentsOnStampedInstance() {
    reply(false, "{\"directory\":\"" + DIR + "\",\"commit\":\"" + COMMIT_A + "\"}");
    assertEquals(new HostWorkspace.Checkout(DIR, COMMIT_A), adapter.prepare(TARGET));
    assertSent(
        "PREPARE", 25, "\"sessionId\":\"" + SESSION + "\"", "\"threadId\":\"" + THREAD + "\"");

    assertEquals(new HostWorkspace.Checkout(DIR, COMMIT_A), adapter.fork(TARGET, COMMIT_A));
    assertSent("FORK", 25, "\"commit\":\"" + COMMIT_A + "\"");

    reply(false, "{\"commit\":\"" + COMMIT_A + "\"}");
    assertEquals(COMMIT_A, adapter.captureReadOnly(TARGET, OPERATION));
    assertSent("CAPTURE_READ_ONLY", 25, "\"operationId\":\"" + OPERATION + "\"");
    assertEquals(COMMIT_A, adapter.snapshot(TARGET, OPERATION));
    assertSent("SNAPSHOT", 25, "\"operationId\":\"" + OPERATION + "\"");

    reply(false, "{\"ticket\":\"" + TICKET + "\"}");
    assertEquals(TICKET, adapter.armRebuild(TARGET));
    assertSent(
        "ARM_REBUILD", 25, "\"sessionId\":\"" + SESSION + "\"", "\"threadId\":\"" + THREAD + "\"");

    reply(false, "{\"commit\":\"" + COMMIT_A + "\"}");
    assertEquals(COMMIT_A, adapter.rebuild(TARGET, TICKET));
    assertSent("REBUILD", 25, "\"ticket\":\"" + TICKET + "\"");

    reply(false, "{}");
    adapter.fenceRebuild(TARGET);
    assertSent("FENCE_REBUILD", 25);

    adapter.deleteManaged(TARGET, true);
    assertSent("DELETE_MANAGED", 25, "\"lastSession\":true");
    reply(false, "{\"ok\":true}");
    assertThrows(DomainException.class, () -> adapter.deleteManaged(TARGET, false));
    reply(true, "{\"code\":\"WORKSPACE_CLEANUP_UNCONFIRMED\"}");
    assertEquals(
        HostWorkspace.WORKSPACE_CLEANUP_UNCONFIRMED,
        assertThrows(DomainException.class, () -> adapter.deleteManaged(TARGET, false)).reason());

    reply(false, "{\"directory\":\"" + DIR + "\",\"commit\":\"\"}");
    DomainException missingCommit =
        assertThrows(DomainException.class, () -> adapter.prepare(TARGET));
    assertEquals(HostWorkspace.WORKSPACE_UNAVAILABLE, missingCommit.reason());
  }

  @Test
  void rebuildTicketAndFenceValidateStrictShapesTimeoutsAndInstanceConsistency() {
    for (String badTicketJson :
        List.of(
            "{\"ticket\":\"1-1-1-1-1\"}",
            "{\"ticket\":\"" + TICKET.toString().toUpperCase() + "\"}",
            "{\"ticket\":null}",
            "{}",
            "{\"ticket\":\"" + TICKET + "\",\"extra\":1}")) {
      reply(false, badTicketJson);
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(DomainException.class, () -> adapter.armRebuild(TARGET)).reason(),
          badTicketJson);
    }

    for (String badFenceJson : List.of("{\"ok\":true}", "{\"extra\":1}")) {
      reply(false, badFenceJson);
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(DomainException.class, () -> adapter.fenceRebuild(TARGET)).reason(),
          badFenceJson);
    }

    // Stale/consumed ticket rejection maps to a stable conflict reason without leaking daemon text.
    reply(true, "{\"code\":\"WORKSPACE_REBUILD_TICKET\",\"message\":\"raw /private/ticket\"}");
    DomainException ticketFailure =
        assertThrows(DomainException.class, () -> adapter.rebuild(TARGET, TICKET));
    assertEquals(DomainErrorCode.CONFLICT, ticketFailure.code());
    assertEquals(HostWorkspace.WORKSPACE_REBUILD_TICKET, ticketFailure.reason());
    assertFalse(ticketFailure.getMessage().contains("/private"));

    // Timeout/failed terminal signal never pretends fence, arm or rebuild succeeded.
    doAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionListener listener = invocation.getArgument(3);
              listener.onError(new TimeoutException("remote stalled"));
              return handle;
            })
        .when(daemons)
        .invokeOnReadyInstance(any(), any(), any(), any());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.armRebuild(TARGET)).reason());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.rebuild(TARGET, TICKET)).reason());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.fenceRebuild(TARGET)).reason());

    // Daemon instance mismatch is reported as stale for all three operations.
    doThrow(new EnvironmentDaemonInstanceMismatchException())
        .when(daemons)
        .invokeOnReadyInstance(any(), any(), any(), any());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        assertThrows(DomainException.class, () -> adapter.armRebuild(TARGET)).reason());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        assertThrows(DomainException.class, () -> adapter.rebuild(TARGET, TICKET)).reason());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        assertThrows(DomainException.class, () -> adapter.fenceRebuild(TARGET)).reason());

    // Null ticket or target is rejected before touching the daemon.
    reset(daemons);
    assertThrows(DomainException.class, () -> adapter.rebuild(TARGET, null));
    assertThrows(DomainException.class, () -> adapter.armRebuild(null));
    assertThrows(DomainException.class, () -> adapter.fenceRebuild(null));
    verifyNoInteractions(daemons);
  }

  @Test
  void inspectMapsNullableCommitAndStrictReasonAllowlist() {
    reply(
        false,
        "{\"directory\":\""
            + DIR
            + "\",\"commit\":\""
            + COMMIT_B
            + "\",\"unavailableReason\":null}");
    assertEquals(new HostWorkspace.Status(DIR, COMMIT_B, null), adapter.inspect(TARGET));

    reply(
        false,
        "{\"directory\":\"" + DIR + "\",\"commit\":null,\"unavailableReason\":\"NOT_PREPARED\"}");
    assertEquals(new HostWorkspace.Status(DIR, null, "NOT_PREPARED"), adapter.inspect(TARGET));

    for (String bad :
        List.of(
            "{\"directory\":\"" + DIR + "\",\"commit\":null,\"unavailableReason\":null}",
            "{\"directory\":\"" + DIR + "\",\"commit\":null,\"unavailableReason\":\"WEIRD\"}",
            "{\"commit\":null,\"unavailableReason\":\"NOT_PREPARED\"}")) {
      reply(false, bad);
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(DomainException.class, () -> adapter.inspect(TARGET)).reason());
    }
  }

  @Test
  void mergeBaseAcceptsOnlyExplicitNullForNoBaseAndNeverEmptyOrMissingField() {
    reply(false, "{\"commit\":null}");
    assertNull(adapter.mergeBase(STAMP, SESSION, COMMIT_A, COMMIT_B));
    assertSent(
        "MERGE_BASE", 15, "\"source\":\"" + COMMIT_A + "\"", "\"target\":\"" + COMMIT_B + "\"");

    reply(false, "{\"commit\":\"" + COMMIT_A + "\"}");
    assertEquals(COMMIT_A, adapter.mergeBase(STAMP, SESSION, COMMIT_A, COMMIT_B));

    for (String invalid :
        List.of("{\"commit\":\"\"}", "{}", "{\"commit\":123}", "{\"commit\":\"\" , \"extra\":1}")) {
      reply(false, invalid);
      assertEquals(
          HostWorkspace.WORKSPACE_UNAVAILABLE,
          assertThrows(
                  DomainException.class,
                  () -> adapter.mergeBase(STAMP, SESSION, COMMIT_A, COMMIT_B))
              .reason(),
          invalid);
    }

    reply(true, "{\"code\":\"WORKSPACE_COMMIT_UNAVAILABLE\"}");
    DomainException missing =
        assertThrows(
            DomainException.class, () -> adapter.mergeBase(STAMP, SESSION, COMMIT_A, COMMIT_B));
    assertEquals(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, missing.reason());

    reply(true, "{\"code\":\"WORKSPACE_UNAVAILABLE\"}");
    DomainException failed =
        assertThrows(
            DomainException.class, () -> adapter.mergeBase(STAMP, SESSION, COMMIT_A, COMMIT_B));
    assertEquals(HostWorkspace.WORKSPACE_UNAVAILABLE, failed.reason());
  }

  @Test
  void diffAndReadValidateReturnedShapesLimitsAndZeroBytePayload() {
    reply(false, "{\"changes\":[{\"path\":\"src/a.java\",\"kind\":\"MODIFIED\"}]}");
    assertEquals(
        List.of(new HostWorkspace.Change("src/a.java", "MODIFIED")),
        adapter.diff(STAMP, SESSION, COMMIT_A, COMMIT_B));
    assertSent("DIFF", 15, "\"from\":\"" + COMMIT_A + "\"", "\"to\":\"" + COMMIT_B + "\"");

    reply(false, "{\"changes\":[{\"path\":\"src/a.java\",\"kind\":\"RENAMED\"}]}");
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.diff(STAMP, SESSION, COMMIT_A, COMMIT_B))
            .reason());

    reply(false, "{\"changes\":[{\"path\":\"C:/a.java\",\"kind\":\"MODIFIED\"}]}");
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.diff(STAMP, SESSION, COMMIT_A, COMMIT_B))
            .reason());

    reply(false, "{\"size\":0,\"data\":\"\"}");
    assertArrayEquals(new byte[0], adapter.read(STAMP, SESSION, COMMIT_A, "empty.txt", 1024));

    byte[] content = "binary\0payload".getBytes(StandardCharsets.UTF_8);
    String encoded = Base64.getEncoder().encodeToString(content);
    reply(false, "{\"size\":" + content.length + ",\"data\":\"" + encoded + "\"}");
    assertArrayEquals(content, adapter.read(STAMP, SESSION, COMMIT_A, "bin.dat", 1024));
    assertSent("READ", 15, "\"filePath\":\"bin.dat\"", "\"maxBytes\":1024");

    reply(false, "{\"size\":2,\"data\":\"" + encoded + "\"}");
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(
                DomainException.class,
                () -> adapter.read(STAMP, SESSION, COMMIT_A, "bin.dat", 1024))
            .reason());

    // Success responses carrying unexpected tool contents are rejected.
    when(daemons.invokeOnReadyInstance(
            eq(STAMP.environmentId()), eq(STAMP.daemonInstanceId()), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
              invocation
                  .getArgument(3, EnvironmentCapabilityExecutionListener.class)
                  .onComplete(
                      new EnvironmentCapabilityResult(
                          request.call().id(),
                          List.of(new TextResultContent("unexpected")),
                          false,
                          "{\"size\":0,\"data\":\"\"}"));
              return handle;
            });
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.read(STAMP, SESSION, COMMIT_A, "e", 10))
            .reason());
  }

  @Test
  void relativePathShapeMatchesSharedGoJavaVectors() {
    List<String> valid =
        List.of("a.txt", "src/dir/file-name_1.go", "a".repeat(4096), "文".repeat(1365));
    List<String> invalid =
        List.of(
            "",
            ".",
            "..",
            "./a.txt",
            "a/./b.txt",
            "a/../b.txt",
            "a//b.txt",
            "/a.txt",
            "a.txt/",
            "a\\b.txt",
            "C:/a.txt",
            "C:a.txt",
            "dir/a:b.txt",
            ".git/config",
            ".git",
            ".env",
            "dir/.env.local",
            ".ssh/id_rsa",
            "dir/id_ed25519",
            "keys/cert.pem",
            "a\nb.txt",
            "a\0b.txt",
            "a".repeat(4097),
            "文".repeat(1366));
    for (String path : valid) {
      assertTrue(EnvironmentHostWorkspaceAdapter.validRelativePath(path), path);
    }
    for (String path : invalid) {
      assertFalse(EnvironmentHostWorkspaceAdapter.validRelativePath(path), path);
      assertThrows(
          DomainException.class, () -> EnvironmentHostWorkspaceAdapter.requireRead(path, 100));
    }
    verifyNoInteractions(daemons);
  }

  @Test
  void stableErrorCodesSeparateMaterialCommitAndRepositoryCorruption() {
    DomainException material =
        EnvironmentHostWorkspaceAdapter.errorForCode(HostWorkspace.WORKSPACE_MATERIAL_UNAVAILABLE);
    assertEquals(DomainErrorCode.NOT_FOUND, material.code());
    assertEquals(HostWorkspace.WORKSPACE_MATERIAL_UNAVAILABLE, material.reason());

    DomainException commit =
        EnvironmentHostWorkspaceAdapter.errorForCode(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE);
    assertEquals(DomainErrorCode.CONFLICT, commit.code());
    assertEquals(HostWorkspace.WORKSPACE_COMMIT_UNAVAILABLE, commit.reason());

    DomainException corrupt =
        EnvironmentHostWorkspaceAdapter.errorForCode(HostWorkspace.WORKSPACE_REPOSITORY_CORRUPT);
    assertEquals(DomainErrorCode.CONFLICT, corrupt.code());
    assertEquals(HostWorkspace.WORKSPACE_REPOSITORY_CORRUPT, corrupt.reason());

    DomainException unparsed =
        EnvironmentHostWorkspaceAdapter.mapDaemonError(
            new EnvironmentCapabilityResult("c", List.of(), true, "{}"));
    assertEquals(HostWorkspace.WORKSPACE_UNAVAILABLE, unparsed.reason());
  }

  @Test
  void invalidArgumentsAreRejectedBeforeDaemonAndErrorsHideRawOutput() {
    assertThrows(DomainException.class, () -> adapter.fork(TARGET, "deadbeef"));
    assertThrows(DomainException.class, () -> adapter.fork(TARGET, COMMIT_A.toUpperCase()));
    assertThrows(
        DomainException.class, () -> adapter.read(STAMP, SESSION, COMMIT_A, "../outside", 10));
    assertThrows(
        DomainException.class,
        () -> adapter.read(STAMP, SESSION, COMMIT_A, "a.txt", HostWorkspace.MAX_READ_BYTES + 1));
    assertThrows(DomainException.class, () -> adapter.read(STAMP, SESSION, COMMIT_A, "a.txt", 0));
    assertThrows(
        DomainException.class,
        () -> adapter.prepare(new HostWorkspace.Target(STAMP, null, THREAD)));
    verifyNoInteractions(daemons);

    String dirty = "fatal: token=secret-value under /private/internal/path";
    when(daemons.invokeOnReadyInstance(
            eq(STAMP.environmentId()), eq(STAMP.daemonInstanceId()), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
              invocation
                  .getArgument(3, EnvironmentCapabilityExecutionListener.class)
                  .onComplete(
                      new EnvironmentCapabilityResult(
                          request.call().id(),
                          List.of(new TextResultContent(dirty)),
                          true,
                          "{\"code\":\"" + HostWorkspace.WORKSPACE_UNHEALTHY + "\"}"));
              return handle;
            });
    DomainException unhealthy = assertThrows(DomainException.class, () -> adapter.prepare(TARGET));
    assertEquals(DomainErrorCode.CONFLICT, unhealthy.code());
    assertEquals(HostWorkspace.WORKSPACE_UNHEALTHY, unhealthy.reason());
    assertFalse(unhealthy.getMessage().contains("secret-value"));
    assertFalse(unhealthy.getMessage().contains("/private"));

    doThrow(new EnvironmentDaemonInstanceMismatchException())
        .when(daemons)
        .invokeOnReadyInstance(any(), any(), any(), any());
    assertEquals(
        EnvironmentHostQueries.HOST_PREPARATION_STALE,
        assertThrows(DomainException.class, () -> adapter.prepare(TARGET)).reason());
    assertFalse(adapter.available(STAMP));
  }

  @Test
  void availableReflectsProbeAndMismatchedCallIdsAreRejected() {
    reply(false, "{\"available\":true}");
    assertTrue(adapter.available(STAMP));
    assertSent("AVAILABLE", 10);

    reply(false, "{\"available\":false}");
    assertFalse(adapter.available(STAMP));

    when(daemons.invokeOnReadyInstance(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              invocation
                  .getArgument(3, EnvironmentCapabilityExecutionListener.class)
                  .onComplete(
                      new EnvironmentCapabilityResult("other-call", List.of(), false, "{}"));
              return handle;
            });
    assertEquals(
        HostWorkspace.WORKSPACE_UNAVAILABLE,
        assertThrows(DomainException.class, () -> adapter.prepare(TARGET)).reason());
  }

  @Test
  void hostWorkspaceIsWiredAsSpringServiceAndNeverRegisteredAsModelTool() {
    Import imports = EnvironmentClusterConfiguration.class.getAnnotation(Import.class);
    assertInstanceOf(Import.class, imports);
    assertTrue(List.of(imports.value()).contains(EnvironmentHostWorkspaceRoutingService.class));
    assertTrue(List.of(imports.value()).contains(EnvironmentHostWorkspaceRpcHandler.class));
    assertTrue(
        List.of(EnvironmentHostWorkspaceRoutingService.class.getInterfaces())
            .contains(HostWorkspace.class));

    var taskTool = mock(Tool.class);
    when(taskTool.descriptor())
        .thenReturn(
            new ToolDescriptor(
                "task",
                "task description",
                "task",
                new InputSchema(null, Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofMinutes(1)));
    var catalog =
        BuiltinToolCatalog.create(
            mock(ResourceReadGateway.class),
            taskTool,
            (Supplier<JobOperations>) () -> mock(JobOperations.class));
    for (var contribution : catalog.tools()) {
      if (contribution.tool() instanceof EnvironmentCapabilityTool environmentTool) {
        assertFalse(
            environmentTool.capability().id().equals(EnvironmentCapabilityIds.HOST_WORKSPACE));
      }
    }
    assertEquals(
        "host.workspace",
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.HOST_WORKSPACE).id().value());
  }

  @Test
  void inspectStatusWhitelistAndSafeRebuildSetAreClosed() {
    assertEquals(10, EnvironmentHostWorkspaceAdapter.INSPECT_REASONS.size());
    for (String reason : EnvironmentHostWorkspaceAdapter.INSPECT_REASONS) {
      reply(
          false,
          "{\"directory\":\""
              + DIR
              + "\",\"commit\":null,\"unavailableReason\":\""
              + reason
              + "\"}");
      HostWorkspace.Status status = adapter.inspect(TARGET);
      assertEquals(reason, status.unavailableReason());
    }
    assertEquals(
        Set.of(
            "REPOSITORY_CORRUPT",
            "UNSAFE_GIT_CONFIG",
            "WORKTREE_GIT_FILE_MISSING",
            "THREAD_BRANCH_MISSING"),
        HostWorkspace.SAFE_REBUILD_REASONS);
    // Transient/ordinary failures, ownership and unsafe metadata are never in the rebuildable set.
    for (String forbidden :
        Set.of(
            "REPOSITORY_UNAVAILABLE",
            "NOT_PREPARED",
            "UNSAFE_METADATA",
            "WORKTREE_OWNERSHIP_UNVERIFIED",
            "THREAD_BRANCH_MISMATCH")) {
      assertFalse(HostWorkspace.SAFE_REBUILD_REASONS.contains(forbidden));
    }
  }

  private void assertSent(String op, int timeoutSeconds, String... fragments) {
    EnvironmentCapabilityExecutionRequest request = lastRequest.get();
    assertEquals(EnvironmentCapabilityIds.HOST_WORKSPACE, request.descriptor().id());
    assertEquals(Duration.ofSeconds(timeoutSeconds), request.timeout());
    assertEquals(op, JsonValues.readTree(request.call().argumentsJson()).path("op").stringValue());
    String json = request.call().argumentsJson();
    for (String fragment : fragments) {
      assertTrue(json.contains(fragment), () -> json + " must contain " + fragment);
    }
  }

  private void reply(boolean error, String details) {
    when(daemons.invokeOnReadyInstance(
            eq(STAMP.environmentId()), eq(STAMP.daemonInstanceId()), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
              lastRequest.set(request);
              invocation
                  .getArgument(3, EnvironmentCapabilityExecutionListener.class)
                  .onComplete(
                      new EnvironmentCapabilityResult(
                          request.call().id(), List.of(), error, details));
              return handle;
            });
  }
}
