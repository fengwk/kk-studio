package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

class PluginToolTest {

  @Test
  void definitionAndRequestRejectMissingRequiredFields() {
    // The host can dispatch by name and correlate operations without inspecting the argument JSON.
    InputSchema schema = new InputSchema(null, Map.of(), Set.of(), false);
    assertEquals(schema, new PluginTool.Definition("search", "Search", schema).inputSchema());
    assertThrows(
        IllegalArgumentException.class, () -> new PluginTool.Definition(" ", "Search", schema));
    assertThrows(
        IllegalArgumentException.class, () -> new PluginTool.Definition("search", " ", schema));
    assertThrows(
        NullPointerException.class, () -> new PluginTool.Definition("search", "Search", null));
    assertEquals("{}", new PluginTool.Request("operation", "{}", null).argumentsJson());
    assertThrows(IllegalArgumentException.class, () -> new PluginTool.Request(" ", "{}", null));
    assertThrows(NullPointerException.class, () -> new PluginTool.Request("operation", null, null));
  }

  @Test
  void definitionFreezesOnlyDeclaredUriAndUriListFileParameters() {
    var uri = new StringSchema("Resource URI");
    var flag = new BooleanSchema("Enabled");
    var schema =
        new InputSchema(
            null,
            Map.of(
                "cover",
                uri,
                "pages",
                new ArraySchema("Pages", uri),
                "preview",
                flag,
                "flags",
                new ArraySchema("Flags", flag)),
            Set.of(),
            false);
    var files = new HashSet<>(Set.of("cover", "pages"));
    var definition = new PluginTool.Definition("publish", "Publish", schema, files);
    files.clear();
    assertEquals(Set.of("cover", "pages"), definition.fileParameters());
    assertThrows(UnsupportedOperationException.class, () -> definition.fileParameters().clear());

    for (String invalid : List.of("unknown", "preview", "flags")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new PluginTool.Definition("publish", "Publish", schema, Set.of(invalid)));
    }
  }

  @Test
  void requestRequiresPositiveSessionIdWhenPresent() {
    assertEquals(1L, new PluginTool.Request("operation", "{}", 1L).sessionId());
    assertThrows(
        IllegalArgumentException.class, () -> new PluginTool.Request("operation", "{}", 0L));
    assertThrows(
        IllegalArgumentException.class, () -> new PluginTool.Request("operation", "{}", -1L));
  }

  @Test
  void resultFreezesContentsAndProjectsFailureAsText() {
    List<ResultContent> contents = new ArrayList<>(List.of(new TextResultContent("done")));
    var result = new PluginTool.Result(contents, false);
    contents.clear();
    assertEquals(List.of(new TextResultContent("done")), result.contents());
    assertThrows(UnsupportedOperationException.class, () -> result.contents().clear());

    var failure = PluginTool.Result.failure("failed");
    assertTrue(failure.error());
    assertEquals(List.of(new TextResultContent("failed")), failure.contents());
  }
}
