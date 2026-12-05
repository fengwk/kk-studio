package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;

import java.util.ArrayList;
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
  void resultFreezesContentsAndProjectsFailureAsText() {
    List<ResultContent> contents = new ArrayList<>(List.of(new TextResultContent("done")));
    var result = new PluginTool.Result(contents, false, "{}");
    contents.clear();
    assertEquals(List.of(new TextResultContent("done")), result.contents());
    assertThrows(UnsupportedOperationException.class, () -> result.contents().clear());

    var failure = PluginTool.Result.failure("failed");
    assertTrue(failure.error());
    assertEquals(List.of(new TextResultContent("failed")), failure.contents());
    assertEquals("{}", failure.detailsJson());
  }
}
