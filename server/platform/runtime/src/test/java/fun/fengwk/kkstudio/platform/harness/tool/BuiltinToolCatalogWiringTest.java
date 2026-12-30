package fun.fengwk.kkstudio.platform.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.harness.model.ProviderResourceMaterializer;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.HarnessPostgresSpringTestSupport;

/** 验证固定 {@link HarnessCatalog} 及其资源组件各装配一次。 */
class BuiltinToolCatalogWiringTest extends HarnessPostgresSpringTestSupport {

  @Autowired private HarnessCatalog harnessCatalog;
  @Autowired private ApplicationContext context;

  @Test
  void componentScanWiresSingleCatalogAndResourceBeansExactlyOnce() {
    assertEquals(1, context.getBeansOfType(ProviderResourceMaterializer.class).size());
    assertEquals(1, context.getBeansOfType(ToolResultHistoryMaterializer.class).size());
    assertEquals(1, context.getBeansOfType(HarnessCatalog.class).size());
    assertTrue(harnessCatalog.findTool(BuiltinTools.READ).isPresent());
    assertTrue(harnessCatalog.findTool(BuiltinTools.TASK).isPresent());
  }
}
