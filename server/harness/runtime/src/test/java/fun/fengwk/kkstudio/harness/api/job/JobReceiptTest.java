package fun.fengwk.kkstudio.harness.api.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class JobReceiptTest {
  @Test
  void acceptsEveryTerminalStatusWithUnknownOptionalFacts() {
    for (JobStatus status : JobStatus.values()) {
      if (status.isTerminal()) {
        var receipt = receipt("job", status, "title", null, null);
        assertEquals(status, receipt.status());
      }
    }
  }

  @Test
  void rejectsNonterminalStatus() {
    for (JobStatus status : new JobStatus[] {JobStatus.RUNNING, JobStatus.STOPPING}) {
      assertThrows(
          IllegalArgumentException.class, () -> receipt("job", status, "title", null, null));
    }
  }

  @Test
  void limitsJobIdentityByUtf8Bytes() {
    receipt("x".repeat(256), JobStatus.COMPLETED, "title", null, null);
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt("界".repeat(86), JobStatus.COMPLETED, "title", null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt(" ", JobStatus.COMPLETED, "title", null, null));
  }

  @Test
  void keepsLargeReportAndErrorComplete() {
    String large = "界".repeat(10000);
    var receipt = receipt("job", JobStatus.FAILED, "title", large, large);
    assertEquals(large, receipt.report());
    assertEquals(large, receipt.error());
  }

  @Test
  void requiresBoundedNonblankTitle() {
    receipt("job", JobStatus.COMPLETED, "x".repeat(200), null, null);
    receipt("job", JobStatus.COMPLETED, "\uD83D\uDE00".repeat(200), null, null);
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt("job", JobStatus.COMPLETED, "x".repeat(201), null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt("job", JobStatus.COMPLETED, "\uD83D\uDE00".repeat(201), null, null));
    assertThrows(
        IllegalArgumentException.class, () -> receipt("job", JobStatus.COMPLETED, " ", null, null));
  }

  private static JobReceipt receipt(
      String id, JobStatus status, String title, String report, String error) {
    return new JobReceipt(
        id, JobKind.SUBAGENT, status, title, null, null, report, error, null, JobSource.NATIVE);
  }
}
