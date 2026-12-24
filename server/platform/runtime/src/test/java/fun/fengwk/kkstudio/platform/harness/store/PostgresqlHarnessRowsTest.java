package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.time.Instant;

/** 数据库时间戳转换的毫秒精度边界。 */
class PostgresqlHarnessRowsTest {

  @Test
  void timestampUsesMillisecondPrecision() {
    Instant instant = Instant.parse("2026-01-01T00:00:00.123Z");
    assertNull(PostgresqlHarnessRows.timestamp(null));
    assertEquals(instant, PostgresqlHarnessRows.timestamp(instant).toInstant());
    assertThrows(
        IllegalArgumentException.class,
        () -> PostgresqlHarnessRows.timestamp(instant.plusNanos(1)));
  }
}
