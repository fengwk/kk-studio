package fun.fengwk.kkstudio.platform.catalog.tool;

import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@link ToolCatalogQueryService} 单元测试：验证直接读取固定目录并映射可选择工具名称与描述。 */
class ToolCatalogQueryServiceTest {

  @Test
  void listToolsMapsSelectableToolsInCatalogOrder() {
    ToolContribution t1 = contribution("read", "read files", ToolVisibility.SELECTABLE);
    ToolContribution internal = contribution("job_list", "list jobs", ToolVisibility.INTERNAL);
    ToolContribution t2 = contribution("write", "write files", ToolVisibility.SELECTABLE);
    HarnessCatalog catalog = new HarnessCatalog(List.of(t1, internal, t2));

    List<ToolCatalogEntryDTO> dtos =
        new ToolCatalogQueryService(catalog, noPlugins(catalog)).listTools(201L);

    assertEquals(2, dtos.size());
    assertEquals("read", dtos.get(0).getName());
    assertEquals("read files", dtos.get(0).getDescription());
    assertEquals("write", dtos.get(1).getName());
    assertEquals("write files", dtos.get(1).getDescription());
  }

  @Test
  void nullCheckOnConstructor() {
    assertThrows(
        NullPointerException.class,
        () -> new ToolCatalogQueryService(null, noPlugins(new HarnessCatalog(List.of()))));
  }

  private static ToolContribution contribution(
      String name, String description, ToolVisibility visibility) {
    ToolDescriptor descriptor =
        new ToolDescriptor(
            name,
            description,
            name,
            new InputSchema("{}", Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(5));
    Tool tool = mock(Tool.class);
    when(tool.descriptor()).thenReturn(descriptor);
    when(tool.requirements()).thenReturn(ToolRequirements.none());
    return new ToolContribution(new AgentToolDefinition(descriptor, visibility), tool);
  }
}
