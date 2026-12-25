package fun.fengwk.kkstudio.platform.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.builtin.environment.FileTool;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.TaskTool;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.harness.model.ProviderResourceMaterializer;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

/** 验证固定 {@link HarnessCatalog} 是 Spring 单例 bean，并包含全部内置工具。 */
class BuiltinToolCatalogWiringTest extends PostgresSpringTestSupport {

  @Autowired private HarnessCatalog harnessCatalog;
  @Autowired private TaskTool taskTool;
  @Autowired private ApplicationContext context;

  @Test
  void componentScanWiresSingleCatalogAndResourceBeansExactlyOnce() {
    assertEquals(1, context.getBeansOfType(ProviderResourceMaterializer.class).size());
    assertEquals(1, context.getBeansOfType(ToolResultHistoryMaterializer.class).size());
    assertEquals(1, context.getBeansOfType(HarnessCatalog.class).size());
    assertTrue(harnessCatalog.findTool(FileTool.READ_NAME).isPresent());
    assertTrue(harnessCatalog.findTool(BuiltinTools.TASK).isPresent());
  }

  @Test
  void catalogExposesBuiltinSelectableAndInternalToolsWithExpectedVisibility() {
    assertEquals(BuiltinTools.TASK, taskTool.descriptor().name());
    assertEquals(11, harnessCatalog.selectableTools().size());
    assertEquals(
        FileTool.READ_NAME,
        harnessCatalog.findTool(FileTool.READ_NAME).orElseThrow().definition().descriptor().name());
    assertEquals(
        ToolVisibility.SELECTABLE,
        harnessCatalog.findTool(BuiltinTools.TASK).orElseThrow().definition().visibility());
    assertEquals(
        ToolVisibility.INTERNAL,
        harnessCatalog.findTool("job_list").orElseThrow().definition().visibility());
    assertTrue(harnessCatalog.findTool("test_missing_tool").isEmpty());
  }
}
