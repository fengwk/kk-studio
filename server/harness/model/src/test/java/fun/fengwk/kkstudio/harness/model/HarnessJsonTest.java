package fun.fengwk.kkstudio.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

import java.math.BigDecimal;

class HarnessJsonTest {

  /** 诊断解析允许重复键并保留精度，但仍沿用 Jackson 的尾随 token 限制。 */
  @Test
  void lenientDecimalIsIsolatedFromStrictReaders() {
    String duplicate = "{\"n\":1,\"n\":1e-324}";
    String trailing = "{\"n\":1e-324} {}";
    assertEquals(
        new BigDecimal("1e-324"),
        HarnessJson.LENIENT_DECIMAL.readTree(duplicate).get("n").decimalValue());
    assertThrows(JacksonException.class, () -> HarnessJson.LENIENT_DECIMAL.readTree(trailing));
    for (String json : new String[] {duplicate, trailing}) {
      assertThrows(JacksonException.class, () -> HarnessJson.STRICT.readTree(json));
      assertThrows(JacksonException.class, () -> HarnessJson.STRICT_DECIMAL.readTree(json));
    }
    assertFalse(HarnessJson.STRICT.readTree("1.25").isBigDecimal());
  }
}
