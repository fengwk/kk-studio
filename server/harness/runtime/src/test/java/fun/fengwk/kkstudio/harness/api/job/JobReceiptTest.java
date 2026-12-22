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
  void limitsReportAndErrorIndependentlyByUtf8Bytes() {
    String boundary = "界".repeat(5461) + "x";
    receipt("job", JobStatus.FAILED, "title", boundary, boundary);
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt("job", JobStatus.FAILED, "title", boundary + "x", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt("job", JobStatus.FAILED, "title", null, boundary + "x"));
  }

  @Test
  void requiresBoundedNonblankTitle() {
    receipt("job", JobStatus.COMPLETED, "x".repeat(200), null, null);
    assertThrows(
        IllegalArgumentException.class,
        () -> receipt("job", JobStatus.COMPLETED, "x".repeat(201), null, null));
    assertThrows(
        IllegalArgumentException.class, () -> receipt("job", JobStatus.COMPLETED, " ", null, null));
  }

  private static JobReceipt receipt(
      String id, JobStatus status, String title, String report, String error) {
    return new JobReceipt(id, JobKind.SUBAGENT, status, title, null, null, null, report, error);
  }
}
