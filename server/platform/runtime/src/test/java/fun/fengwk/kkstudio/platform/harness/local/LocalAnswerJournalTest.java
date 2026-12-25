package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker.Answer;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.UUID;

class LocalAnswerJournalTest {
  @Test
  void receiptOnlyInvalidAnswerResolvesAsRejected() {
    var journal = HarnessJson.STRICT_DECIMAL.createObjectNode();
    journal.putObject("question").put("requestId", "q");
    var answers = new LocalAnswerJournal(journal);
    var id = UUID.randomUUID();
    answers.admit(id, "q", "digest", "{\"kind\":\"answered\"}");
    var answer = new Answer(id, "q", "{\"kind\":\"answered\"}", true);
    assertTrue(answers.offer(answer));
    var reply =
        new Snapshot(
            State.RUNNING,
            History.COMPLETE,
            "e",
            0,
            0,
            "INVALID_ANSWER",
            "",
            "",
            null,
            false,
            NoStart.UNSPECIFIED);
    assertTrue(answers.record(answer, reply));
    var receipt = answers.receipt(id);
    assertEquals(LocalAnswerReceiptDTO.Status.REJECTED, receipt.status());
    assertEquals("INVALID_ANSWER", receipt.resultCode());
  }
}
