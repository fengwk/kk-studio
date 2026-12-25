package fun.fengwk.kkstudio.canvas.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Adapter 确认未创建的公开原因规则与 Unknown 一致：必填且非空白。 */
class CanvasFunctionFailedExceptionTest {

  @Test
  void reasonIsPublicAndMustNotBeBlank() {
    CanvasFunctionFailedException error =
        new CanvasFunctionFailedException(
            "Seedance generation was not created: JIMENG_PREPARE_FAILED");

    assertEquals("Seedance generation was not created: JIMENG_PREPARE_FAILED", error.getMessage());
    assertThrows(IllegalArgumentException.class, () -> new CanvasFunctionFailedException(null));
    assertThrows(IllegalArgumentException.class, () -> new CanvasFunctionFailedException(""));
    assertThrows(IllegalArgumentException.class, () -> new CanvasFunctionFailedException("   "));
  }
}
