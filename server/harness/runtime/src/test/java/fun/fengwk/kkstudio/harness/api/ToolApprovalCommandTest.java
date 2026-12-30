package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;

import java.util.UUID;

class ToolApprovalCommandTest {

  @Test
  void blankReasonIsNormalizedToMissing() {
    // 空白输入与未填写语义一致，后续拒绝结果使用领域默认原因。
    ToolApprovalCommand command =
        new ToolApprovalCommand(
            TestIds.id(25001L),
            TestIds.id(25002L),
            ToolApprovalDecision.DENIED,
            UUID.randomUUID(),
            "  ");
    assertNull(command.reason());
  }

  @Test
  void nonBlankReasonIsPreserved() {
    ToolApprovalCommand command =
        new ToolApprovalCommand(
            TestIds.id(25003L),
            TestIds.id(25004L),
            ToolApprovalDecision.DENIED,
            UUID.randomUUID(),
            "not allowed");
    assertEquals("not allowed", command.reason());
  }
}
