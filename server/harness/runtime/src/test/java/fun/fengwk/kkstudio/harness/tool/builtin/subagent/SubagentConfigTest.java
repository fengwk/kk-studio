package fun.fengwk.kkstudio.harness.tool.builtin.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** SubagentConfig 的进程级并发与预算参数校验。 */
class SubagentConfigTest {

  /** 合法配置的所有字段原样保留，maxTotalConcurrency 支持 0（不设树级上限）语义。 */
  @Test
  void preservesValidValues() {
    SubagentConfig config = new SubagentConfig(3, 2, 0);

    assertEquals(3, config.maxDepth());
    assertEquals(2, config.maxConcurrency());
    assertEquals(0, config.maxTotalConcurrency());
  }

  /** maxTotalConcurrency 非负；0 表示不限总量。 */
  @Test
  void rejectsNegativeMaxTotalConcurrency() {
    SubagentConfig zero = new SubagentConfig(1, 1, 0);
    assertEquals(0, zero.maxTotalConcurrency());
    assertThrows(IllegalArgumentException.class, () -> new SubagentConfig(1, 1, -1));
  }

  /** maxDepth/maxConcurrency 任一非正都会整体拒绝。 */
  @Test
  void rejectsNonPositiveDepthOrConcurrency() {
    assertThrows(IllegalArgumentException.class, () -> new SubagentConfig(0, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new SubagentConfig(1, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> new SubagentConfig(-1, 1, 0));
  }
}
