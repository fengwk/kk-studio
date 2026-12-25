package fun.fengwk.kkstudio.harness.contributor.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@link HarnessCatalog} 的不可变列表、顺序、可见性过滤与按名查找测试。 */
class HarnessCatalogTest {

  @Test
  void handlesEmptyToolList() {
    HarnessCatalog catalog = new HarnessCatalog(List.of());
    assertTrue(catalog.tools().isEmpty());
    assertTrue(catalog.selectableTools().isEmpty());
    assertTrue(catalog.findTool("read").isEmpty());
  }

  @Test
  void preservesGivenOrderAndFiltersSelectableTools() {
    ToolContribution internalFirst = contribution("job_list", ToolVisibility.INTERNAL);
    ToolContribution read = contribution("read", ToolVisibility.SELECTABLE);
    ToolContribution write = contribution("write", ToolVisibility.SELECTABLE);
    ToolContribution internalLast = contribution("job_cancel", ToolVisibility.INTERNAL);
    HarnessCatalog catalog = new HarnessCatalog(List.of(internalFirst, read, write, internalLast));

    assertEquals(List.of(internalFirst, read, write, internalLast), catalog.tools());
    assertEquals(List.of(read, write), catalog.selectableTools());
    assertSame(internalFirst, catalog.findTool("job_list").orElseThrow());
    assertSame(read, catalog.findTool("read").orElseThrow());
    assertTrue(catalog.findTool("missing").isEmpty());
  }

  @Test
  void rejectsDuplicateToolNames() {
    ToolContribution first = contribution("read", ToolVisibility.SELECTABLE);
    ToolContribution duplicate = contribution("read", ToolVisibility.INTERNAL);
    IllegalStateException error =
        assertThrows(
            IllegalStateException.class, () -> new HarnessCatalog(List.of(first, duplicate)));
    assertEquals("duplicate tool name: read", error.getMessage());
  }

  @Test
  void rejectsNullInputs() {
    assertThrows(NullPointerException.class, () -> new HarnessCatalog(null));
    assertThrows(
        NullPointerException.class,
        () -> new HarnessCatalog(Arrays.asList((ToolContribution) null)));
    HarnessCatalog catalog =
        new HarnessCatalog(List.of(contribution("read", ToolVisibility.SELECTABLE)));
    assertThrows(NullPointerException.class, () -> catalog.findTool(null));
  }

  @Test
  void contributionHoldsOnlyDefinitionAndToolAndReadsLiveRequirementsFromTool() {
    RecordComponent[] components = ToolContribution.class.getRecordComponents();
    assertEquals(
        List.of("definition", "tool"),
        Arrays.stream(components).map(RecordComponent::getName).toList());

    Tool tool = mock(Tool.class);
    ToolDescriptor descriptor = descriptor("read");
    when(tool.descriptor()).thenReturn(descriptor);
    when(tool.requirements()).thenReturn(ToolRequirements.none(), ToolRequirements.routed());

    ToolContribution contribution = ToolContribution.of(tool, ToolVisibility.SELECTABLE);
    assertSame(tool, contribution.tool());
    assertEquals(
        new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE), contribution.definition());
    assertEquals(ToolRequirements.none(), contribution.tool().requirements());
    assertEquals(ToolRequirements.routed(), contribution.tool().requirements());

    assertThrows(NullPointerException.class, () -> new ToolContribution(null, tool));
    assertThrows(
        NullPointerException.class, () -> new ToolContribution(contribution.definition(), null));
  }

  private static ToolContribution contribution(String name, ToolVisibility visibility) {
    Tool tool = mock(Tool.class);
    when(tool.descriptor()).thenReturn(descriptor(name));
    return new ToolContribution(new AgentToolDefinition(descriptor(name), visibility), tool);
  }

  private static ToolDescriptor descriptor(String name) {
    return new ToolDescriptor(
        name,
        name + " description",
        name,
        new InputSchema("schema", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(30));
  }
}
