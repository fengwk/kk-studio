package fun.fengwk.kkstudio.harness.api.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 内部 steering 使用精确 {@code <system-reminder>} 定界符进入历史。 */
class SystemReminderTest {

  @Test
  void wrapUsesTheExactDelimiters() {
    assertEquals("<system-reminder>\nhello\n</system-reminder>", SystemReminder.wrap("hello"));
    assertThrows(IllegalArgumentException.class, () -> SystemReminder.wrap(" "));
    assertThrows(IllegalArgumentException.class, () -> SystemReminder.wrap(""));
    assertThrows(NullPointerException.class, () -> SystemReminder.wrap(null));
  }

  @Test
  void recognizesReminderPrefix() {
    assertTrue(SystemReminder.isReminderText("<system-reminder>\nbody"));
    assertFalse(SystemReminder.isReminderText("<system-reminder>inline"));
    assertFalse(SystemReminder.isReminderText(null));
  }
}
