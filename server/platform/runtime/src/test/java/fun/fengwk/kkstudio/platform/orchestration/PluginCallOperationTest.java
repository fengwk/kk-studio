package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.ExecutionTestRequests.admitted;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.invokeMethod;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.SchemaElement;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransferPhase;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.GlobalStorageToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Binding;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime.Lease;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginResourceScope;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

class PluginCallOperationTest {
  private static final UUID FILE_TOKEN = UUID.randomUUID();
  private static final Long INPUT_UPLOAD = 117L;
  private static final String FILE_SHA256 = "a".repeat(64);
  private static final String SENSITIVE_MARKER = "FAKE-SENSITIVE-MARKER";
  private static final String UNKNOWN_RESULT =
      "{\"issue\":\"tool result is unknown; call was not retried\"}";

  private final ObjectMapper json = new ObjectMapper();
  private final PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);
  private final Lease lease = mock(Lease.class);
  private final PluginCatalogSnapshot snapshot = mock(PluginCatalogSnapshot.class);
  private final PluginTool tool = mock(PluginTool.class);
  private final StorageUploadService uploadService = mock(StorageUploadService.class);
  private final StorageBlobManager blobManager = mock(StorageBlobManager.class);
  private final GlobalStorageToolResultHistoryMaterializer materializer =
      mock(GlobalStorageToolResultHistoryMaterializer.class);
  private final StorageFileGrants grants = mock(StorageFileGrants.class);
  private final PluginExecutionStorage storage =
      new PluginExecutionStorage(uploadService, blobManager, materializer, grants);
  private final Long actor = nextId();
  private final Long session = nextId();
  private final PluginTransferLedger ledger = new PluginTransferLedger(storage);

  @AfterEach
  void stopTransferCleanup() {
    ledger.stop();
  }

  @Test
  void unknownInputHoldExpiresButActiveInvocationKeepsItsInputs() {
    var binding = new PluginTransferLedger.Binding(nextId(), execution(), "my.plugin", "run");
    var activeId = UUID.randomUUID();
    var active =
        ledger.begin(activeId, binding, 1, new PluginTool.Definition("run", "Run", schema()));
    var activeUpload = nextId();
    active.uploads.put("file", activeUpload);
    active.phase = PluginTransferLedger.Phase.RUNNING;
    active.expires = System.nanoTime() - 1;
    var unknownId = UUID.randomUUID();
    var unknown =
        ledger.begin(unknownId, binding, 1, new PluginTool.Definition("run", "Run", schema()));
    var unknownUpload = nextId();
    unknown.uploads.put("file", unknownUpload);
    unknown.uncertain = true;
    ledger.settle(unknown, PluginTransferLedger.Decision.UNKNOWN);
    unknown.expires = System.nanoTime() - 1;
    ledger.sweep();
    verify(uploadService).delete(unknownUpload);
    verify(uploadService, never()).delete(activeUpload);
    assertNull(ledger.find(unknownId, binding));
    assertNotNull(ledger.find(activeId, binding));
  }

  @Test
  void callsOnlyAdmittedActorsPluginAndConvertsCliArguments() throws Exception {
    var schema = schema();
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("my.plugin")));
    when(snapshot.mcpService("my.plugin"))
        .thenReturn(Optional.of(new PluginCatalogSnapshot.McpService("Tools", List.of(tool))));
    when(tool.definition()).thenReturn(new PluginTool.Definition("section.run", "Run", schema));
    when(tool.execute(any()))
        .thenReturn(new PluginTool.Result(List.of(new TextResultContent("done")), false));
    var execution = execution();

    var result =
        operation(registry("my", "my.plugin"))
            .execute(
                new ExecutionRequest(
                    execution,
                    nextId(),
                    List.of(
                        "user:my.plugin",
                        "--tool",
                        "section.run",
                        "--count",
                        "7",
                        "--enabled",
                        "true",
                        "--title",
                        "null"),
                    "control-invocation-id",
                    null,
                    () -> true));

    assertTrue(result.hasResultJson());
    assertEquals(
        json.readTree("{\"contents\":[{\"type\":\"text\",\"text\":\"done\"}],\"error\":false}"),
        json.readTree(result.getResultJson()));
    var request = ArgumentCaptor.forClass(PluginTool.Request.class);
    verify(tool).execute(request.capture());
    assertEquals(
        "{\"count\":7,\"enabled\":true,\"title\":\"null\"}", request.getValue().argumentsJson());
    assertEquals(session, request.getValue().sessionId());
    assertEquals("control-invocation-id", request.getValue().operationId());
    verify(runtime).acquire(actor, "my.plugin");
    verify(runtime, never()).acquire(actor);
    verify(lease).close();
  }

  @Test
  void cannotCallPluginNotInActorsSnapshot() throws Exception {
    when(runtime.acquire(actor, "other.plugin")).thenThrow(DomainException.notFound("plugin"));

    var result =
        operation(registry("my.plugin", "other.plugin"))
            .execute(admitted(execution(), List.of("user:other.plugin", "--tool", "run")));

    assertEquals(ExecutionErrorCode.EXECUTION_UNAVAILABLE, result.getErrorCode());
    verify(tool, never()).execute(any());
    verify(runtime).acquire(actor, "other.plugin");
    verify(runtime, never()).acquire(actor);
  }

  @Test
  void returnsToolFailureTextInErrorEnvelope() throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("my.plugin")));
    when(snapshot.mcpService("my.plugin"))
        .thenReturn(Optional.of(new PluginCatalogSnapshot.McpService("Tools", List.of(tool))));
    when(tool.definition()).thenReturn(new PluginTool.Definition("run", "Run", schema()));
    when(tool.execute(any())).thenReturn(PluginTool.Result.failure("sign in again"));

    var result =
        operation(registry("my.plugin"))
            .execute(
                admitted(execution(), List.of("user:my.plugin", "--tool", "run", "--args", "{}")));

    assertEquals(
        json.readTree(
            "{\"contents\":[{\"type\":\"text\",\"text\":\"sign in again\"}],\"error\":true}"),
        json.readTree(result.getResultJson()));
  }

  @Test
  void rejectsFailureResultWhenPermissionWasRevokedAfterToolReturned() throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("my.plugin")));
    when(snapshot.mcpService("my.plugin"))
        .thenReturn(Optional.of(new PluginCatalogSnapshot.McpService("Tools", List.of(tool))));
    when(tool.definition()).thenReturn(new PluginTool.Definition("run", "Run", schema()));
    var authorized = new AtomicBoolean(true);
    when(tool.execute(any()))
        .thenAnswer(
            invocation -> {
              authorized.set(false);
              return PluginTool.Result.failure("failed");
            });

    var execution = execution();
    Long executionId = 9_007_199_254_740_993L;
    var dispatch =
        new ExecutionOperations(
            ExecutionTestRequests.grants("COLLABORATE"),
            id ->
                executionId.equals(id) && authorized.get()
                    ? Optional.of(execution)
                    : Optional.empty(),
            List.of(operation(registry("my.plugin"))));
    var source = EnvironmentId.of(execution.environment());
    var call =
        ExecutionCall.newBuilder()
            .setOperation("mcp.call")
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(executionId)
                    .setControlId(execution.controlId())
                    .setCwd(execution.cwd()))
            .addAllArgs(List.of("user:my.plugin", "--tool", "run", "--args", "{}"))
            .build();

    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        dispatch.handle(source, "control-invocation-id", call).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        dispatch.handle(source, "revoked-invocation-id", call).getErrorCode());
    verify(tool).execute(any());
  }

  @Test
  void rejectsMalformedExplicitJsonAndWrongScalarType() throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("my.plugin")));
    when(snapshot.mcpService("my.plugin"))
        .thenReturn(Optional.of(new PluginCatalogSnapshot.McpService("Tools", List.of(tool))));
    when(tool.definition()).thenReturn(new PluginTool.Definition("run", "Run", schema()));
    var operation = operation(registry("my.plugin"));

    var invalid =
        operation.execute(
            admitted(
                execution(), List.of("user:my.plugin", "--tool", "run", "--args", "{} trailing")));
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, invalid.getErrorCode());
    verify(tool, never()).execute(any());

    var wrongType =
        operation.execute(
            admitted(
                execution(),
                List.of("user:my.plugin", "--tool", "run", "--enabled", "enabled-ish")));
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, wrongType.getErrorCode());
    verify(tool, never()).execute(any());
  }

  @Test
  void filteredListAcquiresOnlyTheRequestedActorsPlugin() {
    when(runtime.acquire(actor, "chosen.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("chosen.plugin")));
    when(snapshot.mcpService("chosen.plugin"))
        .thenReturn(Optional.of(new PluginCatalogSnapshot.McpService("Tools", List.of(tool))));
    when(tool.definition()).thenReturn(new PluginTool.Definition("read", "Read", schema()));

    var result =
        new PluginListOperation(
                new PluginDiscoveryService(
                    runtime, registry("other.plugin", "chosen.plugin"), null, null),
                json)
            .execute(admitted(execution(), List.of("user:chosen.plugin")));

    assertTrue(result.getResultJson().contains("chosen.plugin"));
    verify(runtime).acquire(actor, "chosen.plugin");
    verify(runtime, never()).acquire(actor);
    verify(lease).close();
  }

  @Test
  void discoveryRequiresEnabledHostAndRechecksExecutionBeforeReturning() {
    var execution = execution();
    var environments = mock(EnvironmentRepository.class);
    var connections = mock(EnvironmentRegistry.class);
    var host = new Environment();
    host.setConfigJson("{}");
    when(environments.selectedMcpServers(host))
        .thenReturn(
            Map.of(
                "search",
                    DaemonConfigCodec.readServer(
                        "search", "{\"type\":\"stdio\",\"command\":\"search\"}"),
                "hidden",
                    DaemonConfigCodec.readServer(
                        "hidden",
                        "{\"type\":\"stdio\",\"command\":\"hidden\",\"enabled\":false}")));
    when(environments.getById(execution.environment())).thenReturn(host);
    var connection = mock(EnvironmentConnection.class);
    when(connections.find(EnvironmentId.of(execution.environment())))
        .thenReturn(Optional.of(connection));
    when(connection.isReady(null)).thenReturn(true);
    when(connection.enabledCapabilities()).thenReturn(List.of("mcp"));
    var list =
        new PluginListOperation(
            new PluginDiscoveryService(runtime, registry(), environments, connections), json);
    assertEquals(
        "{\"servers\":[{\"name\":\"search\"}]}",
        list.execute(admitted(execution, List.of())).getResultJson());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        list.execute(admitted(execution, List.of("hidden"))).getErrorCode());
    var active = new AtomicBoolean(true);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        list.execute(
                new ExecutionRequest(
                    execution,
                    nextId(),
                    List.of("search"),
                    null,
                    null,
                    () -> active.getAndSet(false)))
            .getErrorCode());
    when(connection.enabledCapabilities()).thenReturn(List.of());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE,
        list.execute(admitted(execution, List.of("search"))).getErrorCode());
  }

  @Test
  void refusesTransferUnderAReplacementPluginConfiguration() throws Exception {
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    var call = operation(registry("my.plugin"));
    var binding = new Binding(nextId(), execution(), "my.plugin", "run");
    var transferId = UUID.randomUUID();
    assertTrue(
        transferCall(call, binding, transferId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE)
            .getResultJson()
            .contains("uploads"));

    var old = configured("my.plugin");
    when(snapshot.configuredPlugins())
        .thenReturn(
            List.of(
                new PluginCatalogSnapshot.ConfiguredPlugin(
                    old.descriptor(),
                    new PluginConfig(2, "{}"),
                    old.instance(),
                    old.credentials())));
    var result =
        transferCall(call, binding, transferId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE);
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, result.getErrorCode());
    verify(tool, never()).execute(any());
    verify(uploadService, never()).complete(any());
  }

  @Test
  void bindsTransferToExecutionActorAndTargetAndReturnsReceiptWithoutRetrying() throws Exception {
    prepareFileUpload();
    prepareTool(
        "my.plugin.run", new PluginTool.Result(List.of(new TextResultContent("done")), false));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    Long executionId = nextId();
    UUID operationId = UUID.randomUUID();

    var reserved =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run", fileArgument()),
                "reserve-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
                () -> true));
    assertTrue(reserved.getResultJson().contains("https://storage.test/put"));

    var wrongExecution =
        operation.execute(
            new ExecutionRequest(
                execution,
                nextId(),
                List.of("user:my.plugin", "--tool", "run"),
                "invoke-wrong-execution",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));
    var otherActor =
        new ExecutionLookup.Execution(
            execution.controlId(),
            nextId(),
            execution.session(),
            execution.rootSession(),
            execution.rootThread(),
            execution.space(),
            execution.environment(),
            execution.cwd(),
            execution.agent());
    var wrongActor =
        operation.execute(
            new ExecutionRequest(
                otherActor,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "invoke-wrong-actor",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));
    var wrongTarget =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "other"),
                "invoke-wrong-target",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));
    assertTrue(wrongExecution.getResultJson().contains("unknown"));
    assertTrue(wrongActor.getResultJson().contains("unknown"));
    assertTrue(wrongTarget.getResultJson().contains("unknown"));
    verify(tool, never()).execute(any());

    var invoked =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "invoke-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));
    var duplicate =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "duplicate-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));
    var status =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "status-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS),
                () -> true));

    assertEquals(invoked.getResultJson(), duplicate.getResultJson());
    assertEquals(invoked.getResultJson(), status.getResultJson());
    verify(tool).execute(any());
    verify(uploadService).delete(INPUT_UPLOAD);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  void cachesOnlyReceiptsWithinFullWireByteLimit(int excess) throws Exception {
    prepareFileUpload();
    int limit = 256 << 10;
    // At this length the field tag and protobuf length prefix occupy four bytes.
    int overhead = 4 + "{\"contents\":[{\"type\":\"text\",\"text\":\"\"}],\"error\":true}".length();
    String text = "界".repeat(80_000) + "x".repeat(limit - overhead - 240_000 + excess);
    prepareTool("my.plugin.run", PluginTool.Result.failure(text));
    var call = operation(registry("my.plugin"));
    var binding = new Binding(nextId(), execution(), "my.plugin", "run");
    var id = UUID.randomUUID();
    transferCall(call, binding, id, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE);
    var first = transferCall(call, binding, id, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE);
    assertEquals(limit + excess, first.getSerializedSize());
    var status = transferCall(call, binding, id, PluginTransferPhase.PLUGIN_TRANSFER_STATUS);
    assertEquals(excess == 0 ? first.getResultJson() : UNKNOWN_RESULT, status.getResultJson());
    assertEquals(
        status, transferCall(call, binding, id, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE));
    verify(tool).execute(any());
    verify(uploadService).delete(INPUT_UPLOAD);
  }

  @Test
  void failedReservationProjectionSettlesBeforeReplayAndReleasesOnce() throws Exception {
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    var call = operation(registry("my.plugin"));
    var binding = new Binding(nextId(), execution(), "my.plugin", "run");
    var id = UUID.randomUUID();
    var file = json.readValue(fileArgument(), PluginTransferLedger.FileArgument.class);
    assertEquals(
        PluginTransferLedger.Decision.RESERVATION_FAILED,
        ledger.reserve(
            id,
            binding,
            1,
            tool.definition(),
            List.of(file),
            signed -> {
              throw new IllegalStateException("ticket encoding failed");
            }));
    assertEquals(
        "{\"issue\":\"plugin file reservation failed\"}",
        transferCall(call, binding, id, PluginTransferPhase.PLUGIN_TRANSFER_STATUS)
            .getResultJson());
    assertEquals(
        "{\"issue\":\"plugin transfer is unavailable\"}",
        transferCall(call, binding, id, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE)
            .getResultJson());
    verify(uploadService).reserveStaged(any());
    verify(uploadService).delete(INPUT_UPLOAD);
    verify(tool, never()).execute(any());
  }

  @Test
  void abortReleasesReservedFilesAndPreventsInvocation() throws Exception {
    prepareFileUpload();
    prepareTool(
        "my.plugin.run", new PluginTool.Result(List.of(new TextResultContent("done")), false));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    Long executionId = nextId();
    UUID operationId = UUID.randomUUID();
    operation.execute(
        new ExecutionRequest(
            execution,
            executionId,
            List.of("user:my.plugin", "--tool", "run", fileArgument()),
            "reserve-message",
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
            () -> true));

    var aborted =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "abort-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_ABORT),
                () -> true));
    var invoke =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "invoke-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));

    assertEquals("{}", aborted.getResultJson());
    assertTrue(invoke.getResultJson().contains("cancelled"));
    verify(tool, never()).execute(any());
    verify(uploadService).delete(INPUT_UPLOAD);
  }

  @Test
  void verifiesReservedFileBeforeCallingTool() throws Exception {
    Long blobId = nextId();
    prepareFileUpload(blobId);
    prepareTool(
        "my.plugin.run", new PluginTool.Result(List.of(new TextResultContent("done")), false));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    Long executionId = nextId();
    UUID operationId = UUID.randomUUID();
    operation.execute(
        new ExecutionRequest(
            execution,
            executionId,
            List.of("user:my.plugin", "--tool", "run", fileArgument()),
            "reserve-message",
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
            () -> true));

    operation.execute(
        new ExecutionRequest(
            execution,
            executionId,
            List.of("user:my.plugin", "--tool", "run"),
            "invoke-message",
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true));

    InOrder order = inOrder(uploadService, tool);
    order.verify(uploadService).complete(INPUT_UPLOAD);
    order.verify(tool).execute(any());
    var request = ArgumentCaptor.forClass(PluginTool.Request.class);
    verify(tool).execute(request.capture());
    assertTrue(
        request.getValue().argumentsJson().contains(ResourceRef.blobUploadUri(INPUT_UPLOAD)));
  }

  @Test
  void retainsInputAndStagedOutputUntilUnknownTransferExpires() throws Exception {
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    var outputUpload = nextId();
    when(tool.execute(any()))
        .thenAnswer(
            invocation -> {
              recordOutput(outputUpload);
              throw new IllegalStateException("connection lost");
            });
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    Long executionId = nextId();
    UUID operationId = UUID.randomUUID();
    operation.execute(
        new ExecutionRequest(
            execution,
            executionId,
            List.of("user:my.plugin", "--tool", "run", fileArgument()),
            "reserve-message",
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
            () -> true));

    var unknown =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "invoke-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));
    var status =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "status-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS),
                () -> true));
    var retry =
        operation.execute(
            new ExecutionRequest(
                execution,
                executionId,
                List.of("user:my.plugin", "--tool", "run"),
                "retry-message",
                transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                () -> true));

    assertTrue(unknown.getResultJson().contains("unknown"));
    assertEquals(unknown.getResultJson(), status.getResultJson());
    assertEquals(unknown.getResultJson(), retry.getResultJson());
    verify(tool).execute(any());

    // A status read and a pre-expiry sweep leave both uploads held by the original operation.
    ledger.stop();
    var binding = new Binding(executionId, execution, "my.plugin", "run");
    var entry = ledger.find(operationId, binding);
    assertNotNull(entry);
    ledger.sweep();
    verify(uploadService, never()).delete(any());
    synchronized (entry) {
      entry.expires = System.nanoTime() - 1;
    }
    ledger.sweep();
    ledger.sweep();
    verify(uploadService).delete(INPUT_UPLOAD);
    verify(uploadService).delete(outputUpload);
    assertNull(ledger.find(operationId, binding));
    verify(materializer, never()).materialize(any(), any(), any());
  }

  @Test
  void statusReturnsSuccessfulReceiptWithoutMaterializingAgain() throws Exception {
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    var call = operation(registry("my.plugin"));
    var binding = new Binding(nextId(), execution(), "my.plugin", "run");
    var operationId = UUID.randomUUID();
    var outputUpload = nextId();
    var blobId = nextId();
    var stable = resource(ResourceRef.sessionResourceUri(FILE_TOKEN));
    when(grants.resolve(FILE_TOKEN)).thenReturn(Optional.of(blobId));
    when(materializer.materialize(eq(session), eq("plugin-execution"), any()))
        .thenReturn(new ToolResult("plugin-execution", List.of(stable), false, "{}"));
    var blob = new StorageBlob();
    blob.setRefCount(1);
    blob.setSizeBytes(1);
    blob.setMediaType("image/png");
    blob.setSha256(FILE_SHA256);
    when(blobManager.getBlob(blobId)).thenReturn(blob);
    when(blobManager.presignOriginalUrl(blobId))
        .thenReturn(StoragePresignedUrlDTO.builder().url("https://storage.test/get").build());
    when(tool.execute(any()))
        .thenAnswer(
            invocation -> {
              recordOutput(outputUpload);
              // The peer can see unknown while the original invocation is still producing its
              // result.
              var pending =
                  transferCall(
                      call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS);
              assertTrue(pending.getResultJson().contains("unknown"));
              assertEquals(
                  "{}",
                  transferCall(
                          call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_ABORT)
                      .getResultJson());
              assertEquals(
                  pending,
                  transferCall(
                      call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE));
              verify(uploadService, never()).delete(any());
              return new PluginTool.Result(
                  List.of(resource(ResourceRef.blobUploadUri(outputUpload))), false);
            });
    transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE);
    var result =
        transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE);
    assertEquals("download", json.readTree(result.getResultJson()).at("/contents/0/type").asText());
    for (int i = 0; i < 2; i++) {
      assertEquals(
          result,
          transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS));
    }
    verify(tool).execute(any());
    verify(materializer).materialize(eq(session), eq("plugin-execution"), any());
    var order = inOrder(materializer, uploadService);
    order.verify(materializer).materialize(eq(session), eq("plugin-execution"), any());
    order.verify(uploadService).delete(outputUpload);
    verify(uploadService).delete(outputUpload);
    verify(uploadService).delete(INPUT_UPLOAD);
    verify(grants).resolve(FILE_TOKEN);
    verify(blobManager).presignOriginalUrl(blobId);
  }

  @Test
  void knownFailureReleasesStagedOutputWithoutMaterializing() throws Exception {
    // A plugin-reported failure is definitive even if the tool staged an output before failing.
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    var call = operation(registry("my.plugin"));
    var binding = new Binding(nextId(), execution(), "my.plugin", "run");
    var operationId = UUID.randomUUID();
    var outputUpload = nextId();
    when(tool.execute(any()))
        .thenAnswer(
            invocation -> {
              recordOutput(outputUpload);
              return PluginTool.Result.failure("failed");
            });

    transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE);
    var result =
        transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE);
    assertEquals(
        json.readTree("{\"contents\":[{\"type\":\"text\",\"text\":\"failed\"}],\"error\":true}"),
        json.readTree(result.getResultJson()));
    assertEquals(
        result,
        transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS));
    verify(tool).execute(any());
    verify(materializer, never()).materialize(any(), any(), any());
    verify(uploadService).delete(outputUpload);
    verify(uploadService).delete(INPUT_UPLOAD);
  }

  @Test
  void logsRuntimeFailureWithoutSensitiveValues() throws Exception {
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    when(tool.execute(any())).thenAnswer(invocation -> throwRuntimeFailure());
    var call = operation(registry("my.plugin"));
    var binding = new Binding(nextId(), execution(), "my.plugin", "run");
    var operationId = UUID.randomUUID();
    transferCall(call, binding, operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE);

    var logs = attachLogs();
    try {
      var result =
          call.execute(
              new ExecutionRequest(
                  binding.execution(),
                  binding.executionId(),
                  List.of(
                      "user:" + binding.pluginId(),
                      "--tool",
                      binding.tool(),
                      "--title",
                      SENSITIVE_MARKER),
                  "invoke-message",
                  transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
                  () -> true));
      assertEquals(UNKNOWN_RESULT, result.getResultJson());
      assertFalse(Thread.currentThread().isInterrupted());
    } finally {
      detachLogs(logs);
    }

    assertFailureLog(
        logs, operationId.toString(), IllegalStateException.class, "throwRuntimeFailure");
  }

  @Test
  void logsInterruptionWithoutSensitiveValuesAndKeepsInterruptStatus() throws Exception {
    prepareTool("my.plugin.run", null);
    when(tool.execute(any())).thenAnswer(invocation -> throwInterruption());
    var call = operation(registry("my.plugin"));

    var logs = attachLogs();
    boolean interrupted;
    try {
      var result =
          call.execute(
              new ExecutionRequest(
                  execution(),
                  nextId(),
                  List.of("user:my.plugin", "--tool", "run", "--title", SENSITIVE_MARKER),
                  "control-invocation-id",
                  null,
                  () -> true));
      assertEquals(UNKNOWN_RESULT, result.getResultJson());
    } finally {
      // Clear the flag so it cannot leak into later tests on this thread.
      interrupted = Thread.interrupted();
      detachLogs(logs);
    }

    assertTrue(interrupted);
    assertFailureLog(
        logs, "control-invocation-id", InterruptedException.class, "throwInterruption");
  }

  private static PluginTool.Result throwRuntimeFailure() {
    var failure =
        new IllegalStateException(SENSITIVE_MARKER, new IllegalArgumentException(SENSITIVE_MARKER));
    failure.addSuppressed(new IllegalStateException(SENSITIVE_MARKER));
    throw failure;
  }

  private static PluginTool.Result throwInterruption() throws InterruptedException {
    var failure = new InterruptedException(SENSITIVE_MARKER);
    failure.initCause(new IllegalArgumentException(SENSITIVE_MARKER));
    throw failure;
  }

  private static ListAppender<ILoggingEvent> attachLogs() {
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    ((Logger) LoggerFactory.getLogger(PluginCallService.class)).addAppender(logs);
    return logs;
  }

  private static void detachLogs(ListAppender<ILoggingEvent> logs) {
    ((Logger) LoggerFactory.getLogger(PluginCallService.class)).detachAppender(logs);
    logs.stop();
  }

  private static void assertFailureLog(
      ListAppender<ILoggingEvent> logs,
      String operationId,
      Class<? extends Exception> errorType,
      String throwingMethod) {
    assertEquals(1, logs.list.size());
    var event = logs.list.getFirst();
    var message = event.getFormattedMessage();
    // Check redaction first, and with a fixed message, so a failure never prints the log content.
    assertFalse(message.contains(SENSITIVE_MARKER), "log must not contain sensitive values");
    assertTrue(event.getThrowableProxy() == null, "log must not carry the exception");
    assertEquals(Level.WARN, event.getLevel());
    assertTrue(message.contains("pluginId=my.plugin "));
    assertTrue(message.contains("tool=run "));
    assertTrue(message.contains("operationId=" + operationId + " "));
    assertTrue(message.contains("errorType=" + errorType.getName() + " "));
    assertTrue(
        message.contains(
            "stack=[" + PluginCallOperationTest.class.getName() + "." + throwingMethod + ":"));
  }

  private static void recordOutput(Long uploadId) {
    // Simulate the resource gateway recording a completed staging operation inside the tool scope.
    invokeMethod(PluginResourceScope.class, "recordStagedOutput", uploadId);
  }

  private static ResourceResultContent resource(String uri) {
    return new ResourceResultContent(
        new ResourceRef(uri, "image/png", "output.png", 1L, FILE_SHA256));
  }

  private ExecutionResult transferCall(
      PluginCallOperation call, Binding binding, UUID operationId, PluginTransferPhase phase) {
    var args =
        phase == PluginTransferPhase.PLUGIN_TRANSFER_RESERVE
            ? List.of("user:" + binding.pluginId(), "--tool", binding.tool(), fileArgument())
            : List.of("user:" + binding.pluginId(), "--tool", binding.tool());
    return call.execute(
        new ExecutionRequest(
            binding.execution(),
            binding.executionId(),
            args,
            null,
            transfer(operationId, phase),
            () -> true));
  }

  private PluginCallOperation operation(PluginRegistry plugins) {
    return new PluginCallOperation(
        new PluginCallService(runtime, plugins, json, storage, ledger), json);
  }

  private void prepareTool(String target, PluginTool.Result result) throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("my.plugin")));
    when(snapshot.mcpService("my.plugin"))
        .thenReturn(Optional.of(new PluginCatalogSnapshot.McpService("Tools", List.of(tool))));
    when(tool.definition())
        .thenReturn(
            new PluginTool.Definition(
                target.substring("my.plugin.".length()), "Run", schema(), Set.of("file")));
    if (result != null) {
      when(tool.execute(any())).thenReturn(result);
    }
  }

  private void prepareFileUpload() {
    prepareFileUpload(nextId());
  }

  private void prepareFileUpload(Long blobId) {
    Long uploadId = INPUT_UPLOAD;
    var put =
        StoragePresignedUrlDTO.builder().url("https://storage.test/put").headers(Map.of()).build();
    when(uploadService.reserveStaged(any()))
        .thenReturn(
            new StorageUploadPendingDTO(uploadId.toString(), put, null, null, null, null, null));
    when(uploadService.complete(uploadId))
        .thenReturn(
            new StorageUploadReadyDTO(
                uploadId.toString(), blobId.toString(), null, null, null, null, null));
    var blob = new StorageBlob();
    blob.setId(blobId);
    blob.setRefCount(1);
    when(blobManager.getBlob(blobId)).thenReturn(blob);
  }

  private String fileArgument() {
    return "{\"key\":\"file\",\"name\":\"input.bin\",\"mediaType\":\"application/octet-stream\",\"size\":1,\"sha256\":\""
        + FILE_SHA256
        + "\"}";
  }

  private static PluginTransfer transfer(UUID operationId, PluginTransferPhase phase) {
    return PluginTransfer.newBuilder()
        .setOperationId(operationId.toString())
        .setPhase(phase)
        .build();
  }

  private static PluginRegistry registry(String... pluginIds) {
    List<Plugin> registrations =
        Arrays.stream(pluginIds)
            .map(
                pluginId -> {
                  Plugin plugin = mock(Plugin.class);
                  when(plugin.descriptor())
                      .thenReturn(new PluginDescriptor(pluginId, "Plugin", "1"));
                  return plugin;
                })
            .toList();
    return new PluginRegistry(registrations);
  }

  private static InputSchema schema() {
    Map<String, SchemaElement> properties = new LinkedHashMap<>();
    properties.put("file", new StringSchema("File"));
    properties.put("count", new IntegerSchema("Count"));
    properties.put("enabled", new BooleanSchema("Enabled"));
    properties.put("title", new StringSchema("Title"));
    return new InputSchema("Arguments", properties, Set.of(), false);
  }

  private static PluginCatalogSnapshot.ConfiguredPlugin configured(String pluginId) {
    return new PluginCatalogSnapshot.ConfiguredPlugin(
        new PluginDescriptor(pluginId, "Plugin", "1"),
        new PluginConfig(1, "{}"),
        mock(PluginInstance.class),
        mock(PluginCredentialAccess.class));
  }

  private ExecutionLookup.Execution execution() {
    return execution(actor, nextId());
  }

  private ExecutionLookup.Execution execution(Long owner, Long turn) {
    return new ExecutionLookup.Execution(
        turn, owner, session, session, nextId(), nextId(), nextId(), "/tmp", nextId());
  }
}
