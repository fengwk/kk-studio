package fun.fengwk.kkstudio.harness.runtime.join;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;


/** {@link ThreadJoinReceipt} immutable data record and construction constraints. */
class ThreadJoinReceiptTest {

  private static final Long INVOCATION_ID = TestIds.id(100L);
  private static final Long CHILD_THREAD_ID = TestIds.id(200L);

  @Test
  void acceptsValidReceiptParameters() {
    ThreadJoinReceipt receipt =
        new ThreadJoinReceipt(
            INVOCATION_ID,
            CHILD_THREAD_ID,
            ThreadJoinOutcome.COMPLETED,
            "all tests pass",
            null,
            null);

    assertEquals(INVOCATION_ID, receipt.invocationId());
    assertEquals(CHILD_THREAD_ID, receipt.childThreadId());
    assertEquals(ThreadJoinOutcome.COMPLETED, receipt.outcome());
    assertEquals("all tests pass", receipt.report());
    assertNull(receipt.partialResult());
    assertNull(receipt.error());
  }

  @Test
  void rejectsInvalidConstructorArguments() {
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadJoinReceipt(
                null, CHILD_THREAD_ID, ThreadJoinOutcome.COMPLETED, "r", null, null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadJoinReceipt(
                INVOCATION_ID, null, ThreadJoinOutcome.COMPLETED, "r", null, null));
    assertThrows(
        NullPointerException.class,
        () -> new ThreadJoinReceipt(INVOCATION_ID, CHILD_THREAD_ID, null, "r", null, null));
  }
}
