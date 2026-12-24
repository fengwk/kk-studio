package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.chatspace.ChatSpaceScheduleDispatcher.TickAction;

class ChatSpaceScheduleTickActionTest {
  @ParameterizedTest
  @CsvSource({
    "true,  false, false, SUBMIT",
    "true,  false, true,  RECORD_EXPIRED",
    "true,  true,  false, DISABLE",
    "true,  true,  true,  DISABLE",
    "false, false, false, SKIP_OCCURRENCE",
    "false, false, true,  SKIP_OCCURRENCE",
    "false, true,  false, SKIP_OCCURRENCE",
    "false, true,  true,  SKIP_OCCURRENCE"
  })
  void decidesAdmission(
      boolean acceptsTick, boolean authorizationLost, boolean expired, TickAction expected) {
    assertEquals(
        expected, ChatSpaceScheduleDispatcher.tickAction(acceptsTick, authorizationLost, expired));
  }
}
