package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCancelledException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityFailedException;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;

/** 工具失败与取消错误文本的唯一替换点。 */
class ToolErrorClassifierTest {

  @Test
  void replacesNulInFailureMessage() {
    ToolGateway.Completion completion =
        ToolErrorClassifier.classify(
            "shell", new EnvironmentCapabilityFailedException("boom\u0000err"));
    ToolGateway.Failed failed = assertInstanceOf(ToolGateway.Failed.class, completion);
    assertEquals(ToolErrorClassifier.EXECUTION_FAILED_KIND, failed.error().kind());
    assertTrue(failed.error().message().contains("boom\uFFFDerr"));
    assertTrue(!failed.error().message().contains("\u0000"));
  }

  @Test
  void replacesNulInCancelledReason() {
    ToolGateway.Completion completion =
        ToolErrorClassifier.classify(
            "shell", new EnvironmentCapabilityCancelledException("stop\u0000now"));
    ToolGateway.Cancelled cancelled = assertInstanceOf(ToolGateway.Cancelled.class, completion);
    assertTrue(cancelled.error().message().contains("stop\uFFFDnow"));
    assertTrue(!cancelled.error().message().contains("\u0000"));
  }
}
