package fun.fengwk.kkstudio.harness.environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class EnvironmentIdTest {

  @Test
  void parsesCanonicalDecimalTextWithoutPrecisionLoss() {
    assertEquals(EnvironmentId.of(9007199254740993L), EnvironmentId.parse("9007199254740993"));
    assertEquals(Long.MAX_VALUE, EnvironmentId.parse("9223372036854775807").value());
  }

  @Test
  void rejectsNonCanonicalOrOutOfRangeText() {
    assertThrows(IllegalArgumentException.class, () -> EnvironmentId.parse(null));
    for (String value :
        new String[] {"", " ", "not-an-id", "01", "+1", "0", "-1", "9223372036854775808"}) {
      assertThrows(IllegalArgumentException.class, () -> EnvironmentId.parse(value));
    }
  }

  @Test
  void rejectsNullAndNonPositiveValue() {
    assertThrows(NullPointerException.class, () -> new EnvironmentId(null));
    assertThrows(IllegalArgumentException.class, () -> EnvironmentId.of(0L));
    assertThrows(IllegalArgumentException.class, () -> EnvironmentId.of(-1L));
  }

  @Test
  void toStringReturnsCanonicalValue() {
    assertEquals("9007199254740993", EnvironmentId.of(9007199254740993L).toString());
  }
}
