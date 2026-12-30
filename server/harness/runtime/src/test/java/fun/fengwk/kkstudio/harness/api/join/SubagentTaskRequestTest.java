package fun.fengwk.kkstudio.harness.api.join;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

class SubagentTaskRequestTest {

  private static final Long INVOCATION = TestIds.id(1);
  private static final Long PARENT = TestIds.id(2);

  /** 请求本身守住必需身份、非空指令和正预算，不依赖工具 JSON 校验防止内部误用。 */
  @Test
  void rejectsInvalidDelegationFacts() {
    assertThrows(
        NullPointerException.class,
        () ->
            new SubagentTaskRequest(
                null,
                PARENT,
                "task",
                "coder",
                null,
                null,
                "Review task",
                "call-1",
                TestIds.id(100_000L)));
    assertThrows(
        NullPointerException.class,
        () ->
            new SubagentTaskRequest(
                INVOCATION,
                null,
                "task",
                "coder",
                null,
                null,
                "Review task",
                "call-1",
                TestIds.id(100_000L + (INVOCATION))));
    for (String blank : new String[] {null, "", " \n"}) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new SubagentTaskRequest(
                  INVOCATION,
                  PARENT,
                  blank,
                  "coder",
                  null,
                  null,
                  "Review task",
                  "call-1",
                  TestIds.id(100_000L + (INVOCATION))));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new SubagentTaskRequest(
                  INVOCATION,
                  PARENT,
                  "task",
                  blank,
                  null,
                  null,
                  "Review task",
                  "call-1",
                  TestIds.id(100_000L + (INVOCATION))));
    }
    for (int budget : new int[] {0, -1}) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new SubagentTaskRequest(
                  INVOCATION,
                  PARENT,
                  "task",
                  "coder",
                  budget,
                  null,
                  "Review task",
                  "call-1",
                  TestIds.id(100_000L + (INVOCATION))));
    }
  }

  /** 新建允许缺省预算；继续保留完整指令与目标 Thread，不擅自 trim 或替换身份。 */
  @Test
  void preservesExplicitFactsAndOptionalDefaults() {
    SubagentTaskRequest fresh =
        new SubagentTaskRequest(
            INVOCATION,
            PARENT,
            " task\n",
            "coder",
            null,
            null,
            "Review task",
            "call-1",
            TestIds.id(100_000L + (INVOCATION)));
    assertEquals(" task\n", fresh.prompt());
    assertNull(fresh.maxTurns());
    assertNull(fresh.resumeThreadId());
    Long child = TestIds.id(3);
    SubagentTaskRequest resumed =
        new SubagentTaskRequest(
            INVOCATION, PARENT, "continue", "helper", 1, child, "Review task", "call-1", null);
    assertEquals(child, resumed.resumeThreadId());
    assertEquals(1, resumed.maxTurns());
  }
}
