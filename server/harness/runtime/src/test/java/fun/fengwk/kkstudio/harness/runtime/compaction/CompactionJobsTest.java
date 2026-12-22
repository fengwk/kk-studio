package fun.fengwk.kkstudio.harness.runtime.compaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

class CompactionJobsTest {
  @Test
  void noJobsLeavesSummaryUnchanged() {
    var summary = new CompactionPayload("summary", null);
    assertSame(summary, CompactionJobs.append(summary, List.of()));
  }

  @Test
  void appendsAuthoritativeIdentitiesAndEscapesTaskText() {
    UUID job = UUID.randomUUID();
    UUID child = UUID.randomUUID();
    var join =
        new ThreadJoin(
            job,
            "a".repeat(64),
            UUID.randomUUID(),
            child,
            1L,
            "coder",
            null,
            0L,
            null,
            null,
            null,
            Instant.EPOCH,
            Instant.EPOCH,
            JoinDelivery.NOTIFY_PARENT,
            "Inspect \"files\"",
            "call");
    var result = CompactionJobs.append(new CompactionPayload("summary", null), List.of(join));
    int inventoryStart = result.summaryText().indexOf("[{");
    assertEquals("summary", result.summaryText().substring(0, 7));
    var entry = HarnessJson.STRICT.readTree(result.summaryText().substring(inventoryStart)).get(0);
    assertEquals(job.toString(), entry.path("jobId").asString());
    assertEquals(child.toString(), entry.path("thread_id").asString());
    assertEquals("SUBAGENT", entry.path("kind").asString());
    assertEquals("coder", entry.path("agent").asString());
    assertEquals(join.title(), entry.path("title").asString());
  }
}
