package fun.fengwk.kkstudio.harness.runtime.execution;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class MemoryExecutionExitJournalTest {

  @Test
  void closedJournalRejectsHoldAndRead() {
    MemoryExecutionExitJournal journal = new MemoryExecutionExitJournal();
    journal.close();
    assertAll(
        () -> assertThrows(ExecutionExitJournalException.class, journal::holdUntilProcessExit),
        () -> assertEquals(0, journal.holdRequests()),
        () -> assertThrows(ExecutionExitJournalException.class, journal::loadAll));
  }
}
