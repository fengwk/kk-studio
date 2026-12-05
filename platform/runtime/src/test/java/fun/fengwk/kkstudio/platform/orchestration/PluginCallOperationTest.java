package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.result.BinaryResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.SchemaElement;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransferPhase;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.GlobalStorageToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime.Lease;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class PluginCallOperationTest {
  private static final String FILE_SHA256 = "a".repeat(64);

  private final ObjectMapper json = new ObjectMapper();
  private final PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);
  private final Lease lease = mock(Lease.class);
  private final PluginCatalogSnapshot snapshot = mock(PluginCatalogSnapshot.class);
  private final PluginTool tool = mock(PluginTool.class);
  private final StorageUploadService uploadService = mock(StorageUploadService.class);
  private final StorageBlobManager blobManager = mock(StorageBlobManager.class);
  private final PluginExecutionStorage storage =
      new PluginExecutionStorage(
          uploadService,
          blobManager,
          mock(GlobalStorageToolResultHistoryMaterializer.class),
          mock(SessionBlobRefManager.class));
  private final UUID actor = UUID.randomUUID();
  private final UUID session = UUID.randomUUID();
  private final List<PluginCallOperation> operations = new ArrayList<>();

  @AfterEach
  void stopTransferCleanup() {
    operations.forEach(PluginCallOperation::stop);
  }

  @Test
  void unknownInputHoldExpiresButActiveInvocationKeepsItsInputs() {
    var ledger = new PluginTransferLedger(storage);
    try {
      var binding =
          new PluginTransferLedger.Binding(UUID.randomUUID(), execution(), "my.plugin.run");
      var activeId = UUID.randomUUID();
      var active = ledger.begin(activeId, binding);
      var activeUpload = UUID.randomUUID();
      active.uploads.put("file", activeUpload);
      active.phase = PluginTransferLedger.Phase.RUNNING;
      active.expires = System.nanoTime() - 1;
      var unknownId = UUID.randomUUID();
      var unknown = ledger.begin(unknownId, binding);
      var unknownUpload = UUID.randomUUID();
      unknown.uploads.put("file", unknownUpload);
      ledger.settle(unknown, null, true);
      unknown.expires = System.nanoTime() - 1;
      ledger.sweep();
      verify(uploadService).delete(unknownUpload);
      verify(uploadService, never()).delete(activeUpload);
      assertNull(ledger.find(unknownId, binding));
      assertNotNull(ledger.find(activeId, binding));
    } finally {
      ledger.stop();
    }
  }

  @Test
  void callsOnlyAdmittedActorsPluginAndConvertsCliArguments() throws Exception {
    var schema = schema();
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.pluginTools("my.plugin")).thenReturn(List.of(tool));
    when(tool.definition()).thenReturn(new PluginTool.Definition("section.run", "Run", schema));
    when(tool.execute(any()))
        .thenReturn(new PluginTool.Result(List.of(new TextResultContent("done")), false, "{}"));
    var execution = execution();

    var result =
        operation(registry("my", "my.plugin"))
            .execute(
                execution,
                List.of("my.plugin.section.run", "count=7", "enabled=true", "title=null"),
                "control-invocation-id");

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
  void rendersBinaryContentsAsBase64() throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.pluginTools("my.plugin")).thenReturn(List.of(tool));
    when(tool.definition()).thenReturn(new PluginTool.Definition("run", "Run", schema()));
    when(tool.execute(any()))
        .thenReturn(
            new PluginTool.Result(
                List.of(new BinaryResultContent("application/octet-stream", new byte[] {0, 1, 2})),
                false,
                "{}"));

    var result =
        operation(registry("my.plugin"))
            .execute(execution(), List.of("my.plugin.run", "--args", "{}"));

    assertEquals(
        json.readTree(
            "{\"contents\":[{\"type\":\"binary\",\"data\":\"AAEC\",\"mimeType\":\"application/octet-stream\"}],\"error\":false}"),
        json.readTree(result.getResultJson()));
  }

  @Test
  void cannotCallPluginNotInActorsSnapshot() throws Exception {
    when(runtime.acquire(actor, "other.plugin")).thenThrow(DomainException.notFound("plugin"));

    var result =
        operation(registry("my.plugin", "other.plugin"))
            .execute(execution(), List.of("other.plugin.run"));

    assertEquals("{\"issue\":\"Plugin tool not found\"}", result.getResultJson());
    verify(tool, never()).execute(any());
    verify(runtime).acquire(actor, "other.plugin");
    verify(runtime, never()).acquire(actor);
  }

  @Test
  void omitsPluginErrorPayloadFromTheCliEnvelope() throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.pluginTools("my.plugin")).thenReturn(List.of(tool));
    when(tool.definition()).thenReturn(new PluginTool.Definition("run", "Run", schema()));
    when(tool.execute(any()))
        .thenReturn(
            new PluginTool.Result(
                List.of(new TextResultContent("safe text")),
                true,
                "{\"providerSecret\":\"do-not-echo\"}"));

    var result =
        operation(registry("my.plugin"))
            .execute(execution(), List.of("my.plugin.run", "--args", "{}"));

    assertEquals("{\"error\":true}", result.getResultJson());
    assertFalse(result.getResultJson().contains("do-not-echo"));
  }

  @Test
  void rejectsMalformedExplicitJsonAndPreservesPlainNonJsonCliText() throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.pluginTools("my.plugin")).thenReturn(List.of(tool));
    when(tool.definition()).thenReturn(new PluginTool.Definition("run", "Run", schema()));
    when(tool.execute(any()))
        .thenReturn(new PluginTool.Result(List.of(new TextResultContent("ok")), false, "{}"));
    var operation = operation(registry("my.plugin"));

    var invalid = operation.execute(execution(), List.of("my.plugin.run", "--args", "{} trailing"));
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, invalid.getErrorCode());
    verify(tool, never()).execute(any());

    operation.execute(execution(), List.of("my.plugin.run", "enabled=enabled-ish"));

    var request = ArgumentCaptor.forClass(PluginTool.Request.class);
    verify(tool).execute(request.capture());
    assertEquals("{\"enabled\":\"enabled-ish\"}", request.getValue().argumentsJson());
  }

  @Test
  void filteredListAcquiresOnlyTheRequestedActorsPlugin() {
    when(runtime.acquire(actor, "chosen.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins()).thenReturn(List.of(configured("chosen.plugin")));
    when(snapshot.pluginTools("chosen.plugin")).thenReturn(List.of(tool));
    when(tool.definition()).thenReturn(new PluginTool.Definition("read", "Read", schema()));

    var result =
        new PluginListOperation(runtime, registry("other.plugin", "chosen.plugin"), json)
            .execute(execution(), List.of("chosen.plugin"));

    assertTrue(result.getResultJson().contains("chosen.plugin"));
    verify(runtime).acquire(actor, "chosen.plugin");
    verify(runtime, never()).acquire(actor);
    verify(lease).close();
  }

  @Test
  void bindsTransferToExecutionActorAndTargetAndReturnsReceiptWithoutRetrying() throws Exception {
    prepareFileUpload();
    prepareTool(
        "my.plugin.run",
        new PluginTool.Result(List.of(new TextResultContent("done")), false, "{}"));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    UUID executionId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();

    var reserved =
        operation.execute(
            execution,
            List.of("my.plugin.run", fileArgument()),
            "reserve-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
            () -> true);
    assertTrue(reserved.getResultJson().contains("https://storage.test/put"));

    var wrongExecution =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "invoke-wrong-execution",
            UUID.randomUUID(),
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);
    var wrongActor =
        operation.execute(
            execution(UUID.randomUUID(), UUID.randomUUID()),
            List.of("my.plugin.run"),
            "invoke-wrong-actor",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);
    var wrongTarget =
        operation.execute(
            execution,
            List.of("my.plugin.other"),
            "invoke-wrong-target",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);
    assertTrue(wrongExecution.getResultJson().contains("unknown"));
    assertTrue(wrongActor.getResultJson().contains("unknown"));
    assertTrue(wrongTarget.getResultJson().contains("unknown"));
    verify(tool, never()).execute(any());

    var invoked =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "invoke-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);
    var duplicate =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "duplicate-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);
    var status =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "status-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS),
            () -> true);

    assertEquals(invoked.getResultJson(), duplicate.getResultJson());
    assertEquals(invoked.getResultJson(), status.getResultJson());
    verify(tool).execute(any());
    verify(uploadService).delete(UUID.fromString("11111111-1111-4111-8111-111111111111"));
  }

  @Test
  void abortReleasesReservedFilesAndPreventsInvocation() throws Exception {
    prepareFileUpload();
    prepareTool(
        "my.plugin.run",
        new PluginTool.Result(List.of(new TextResultContent("done")), false, "{}"));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    UUID executionId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    operation.execute(
        execution,
        List.of("my.plugin.run", fileArgument()),
        "reserve-message",
        executionId,
        transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
        () -> true);

    var aborted =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "abort-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_ABORT),
            () -> true);
    var invoke =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "invoke-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);

    assertEquals("{}", aborted.getResultJson());
    assertTrue(invoke.getResultJson().contains("cancelled"));
    verify(tool, never()).execute(any());
    verify(uploadService).delete(UUID.fromString("11111111-1111-4111-8111-111111111111"));
  }

  @Test
  void verifiesReservedFileBeforeCallingTool() throws Exception {
    UUID blobId = UUID.randomUUID();
    prepareFileUpload(blobId);
    prepareTool(
        "my.plugin.run",
        new PluginTool.Result(List.of(new TextResultContent("done")), false, "{}"));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    UUID executionId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    operation.execute(
        execution,
        List.of("my.plugin.run", fileArgument()),
        "reserve-message",
        executionId,
        transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
        () -> true);

    operation.execute(
        execution,
        List.of("my.plugin.run"),
        "invoke-message",
        executionId,
        transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
        () -> true);

    InOrder order = inOrder(uploadService, tool);
    order.verify(uploadService).complete(UUID.fromString("11111111-1111-4111-8111-111111111111"));
    order.verify(tool).execute(any());
    var request = ArgumentCaptor.forClass(PluginTool.Request.class);
    verify(tool).execute(request.capture());
    assertTrue(request.getValue().argumentsJson().contains("resource://files/" + blobId));
  }

  @Test
  void retainsUploadAndUnknownReceiptWhenToolThrows() throws Exception {
    prepareFileUpload();
    prepareTool("my.plugin.run", null);
    when(tool.execute(any())).thenThrow(new IllegalStateException("connection lost"));
    var operation = operation(registry("my.plugin"));
    var execution = execution();
    UUID executionId = UUID.randomUUID();
    UUID operationId = UUID.randomUUID();
    operation.execute(
        execution,
        List.of("my.plugin.run", fileArgument()),
        "reserve-message",
        executionId,
        transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_RESERVE),
        () -> true);

    var unknown =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "invoke-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);
    var status =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "status-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_STATUS),
            () -> true);
    var retry =
        operation.execute(
            execution,
            List.of("my.plugin.run"),
            "retry-message",
            executionId,
            transfer(operationId, PluginTransferPhase.PLUGIN_TRANSFER_INVOKE),
            () -> true);

    assertTrue(unknown.getResultJson().contains("unknown"));
    assertEquals(unknown.getResultJson(), status.getResultJson());
    assertEquals(unknown.getResultJson(), retry.getResultJson());
    verify(tool).execute(any());
    verify(uploadService, never()).delete(any());
  }

  private PluginCallOperation operation(PluginRegistry plugins) {
    var operation = new PluginCallOperation(runtime, plugins, json, storage);
    operations.add(operation);
    return operation;
  }

  private void prepareTool(String target, PluginTool.Result result) throws Exception {
    when(runtime.acquire(actor, "my.plugin")).thenReturn(lease);
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.pluginTools("my.plugin")).thenReturn(List.of(tool));
    when(tool.definition())
        .thenReturn(
            new PluginTool.Definition(target.substring("my.plugin.".length()), "Run", schema()));
    if (result != null) {
      when(tool.execute(any())).thenReturn(result);
    }
  }

  private void prepareFileUpload() {
    prepareFileUpload(UUID.randomUUID());
  }

  private void prepareFileUpload(UUID blobId) {
    UUID uploadId = UUID.fromString("11111111-1111-4111-8111-111111111111");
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
    return "{\"key\":\"count\",\"name\":\"input.bin\",\"mediaType\":\"application/octet-stream\",\"size\":1,\"sha256\":\""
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
    properties.put("count", new IntegerSchema("Count"));
    properties.put("enabled", new BooleanSchema("Enabled"));
    properties.put("title", new StringSchema("Title"));
    return new InputSchema("Arguments", properties, Set.of(), false);
  }

  private static PluginCatalogSnapshot.ConfiguredPlugin configured(String pluginId) {
    return new PluginCatalogSnapshot.ConfiguredPlugin(
        new PluginDescriptor(pluginId, "Plugin", "1"),
        new PluginConfig(1, "{}"),
        mock(PluginInstance.class));
  }

  private ExecutionLookup.Execution execution() {
    return execution(actor, UUID.randomUUID());
  }

  private ExecutionLookup.Execution execution(UUID owner, UUID turn) {
    return new ExecutionLookup.Execution(
        turn, owner, session, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "/tmp");
  }
}
