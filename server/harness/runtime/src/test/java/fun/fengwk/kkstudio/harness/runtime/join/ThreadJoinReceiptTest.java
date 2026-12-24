package fun.fengwk.kkstudio.harness.runtime.join;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;

import java.util.UUID;

/** {@link ThreadJoinReceipt} immutable data record and construction constraints. */
class ThreadJoinReceiptTest {

  private static final UUID INVOCATION_ID = new UUID(0L, 100L);
  private static final UUID CHILD_THREAD_ID = new UUID(0L, 200L);

  @Test
  void acceptsValidReceiptParameters() {
    ThreadJoinReceipt receipt =
        new ThreadJoinReceipt(
            INVOCATION_ID,
            CHILD_THREAD_ID,
            ThreadJoinOutcome.COMPLETED,
            "solve issue",
            "all tests pass",
            null,
            null);

    assertEquals(INVOCATION_ID, receipt.invocationId());
    assertEquals(CHILD_THREAD_ID, receipt.childThreadId());
    assertEquals(ThreadJoinOutcome.COMPLETED, receipt.outcome());
    assertEquals("solve issue", receipt.prompt());
    assertEquals("all tests pass", receipt.report());
    assertNull(receipt.partialResult());
    assertNull(receipt.error());

    String xml = receipt.renderCompletionXml();
    assertTrue(xml.contains("<result>\nall tests pass\n</result>"), xml);
  }

  @Test
  void rejectsInvalidConstructorArguments() {
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadJoinReceipt(
                null, CHILD_THREAD_ID, ThreadJoinOutcome.COMPLETED, "p", "r", null, null));
    assertThrows(
        NullPointerException.class,
        () ->
            new ThreadJoinReceipt(
                INVOCATION_ID, null, ThreadJoinOutcome.COMPLETED, "p", "r", null, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ThreadJoinReceipt(
                    INVOCATION_ID,
                    CHILD_THREAD_ID,
                    ThreadJoinOutcome.COMPLETED,
                    "  ",
                    "r",
                    null,
                    null)
                .renderCompletionXml());
    assertThrows(
        NullPointerException.class,
        () -> new ThreadJoinReceipt(INVOCATION_ID, CHILD_THREAD_ID, null, "p", "r", null, null));
    assertTrue(
        new ThreadJoinReceipt(
                INVOCATION_ID, CHILD_THREAD_ID, ThreadJoinOutcome.COMPLETED, "p", "r", null, null)
            .renderCompletionXml()
            .contains("<result>\nr\n</result>"));
  }
}
