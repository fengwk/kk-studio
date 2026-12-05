package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime.Lease;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class PluginCallOperationTest {
  private final ObjectMapper json = new ObjectMapper();
  private final PluginCatalogRuntime runtime = mock(PluginCatalogRuntime.class);
  private final Lease lease = mock(Lease.class);
  private final PluginCatalogSnapshot snapshot = mock(PluginCatalogSnapshot.class);
  private final PluginTool tool = mock(PluginTool.class);
  private final UUID actor = UUID.randomUUID();
  private final UUID session = UUID.randomUUID();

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
        new PluginCallOperation(runtime, registry("my", "my.plugin"), json)
            .execute(
                execution,
                List.of("my.plugin.section.run", "count=7", "enabled=true", "title=null"),
                "control-invocation-id");

    assertTrue(result.hasResultJson());
    assertEquals(
        "{\"contents\":[{\"type\":\"text\",\"text\":\"done\"}],\"error\":false}",
        result.getResultJson());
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
        new PluginCallOperation(runtime, registry("my.plugin"), json)
            .execute(execution(), List.of("my.plugin.run", "--args", "{}"));

    assertEquals(
        "{\"contents\":[{\"type\":\"binary\",\"data\":\"AAEC\",\"mimeType\":\"application/octet-stream\"}],\"error\":false}",
        result.getResultJson());
  }

  @Test
  void cannotCallPluginNotInActorsSnapshot() throws Exception {
    when(runtime.acquire(actor, "other.plugin")).thenThrow(DomainException.notFound("plugin"));

    var result =
        new PluginCallOperation(runtime, registry("my.plugin", "other.plugin"), json)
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
        new PluginCallOperation(runtime, registry("my.plugin"), json)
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
    var operation = new PluginCallOperation(runtime, registry("my.plugin"), json);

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
    return new ExecutionLookup.Execution(
        UUID.randomUUID(),
        actor,
        session,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "/tmp");
  }
}
