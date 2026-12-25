package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.JoinStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

class SubagentJobsTest {
  @Test
  void noJobsDoesNotReadDisplayFacts() {
    var tx = mock(HarnessStore.Transaction.class);
    var store = mock(JoinStore.class);
    var parent = mock(ThreadState.class);
    when(tx.joins()).thenReturn(store);
    when(parent.id()).thenReturn(UUID.randomUUID());
    when(store.loadIncompleteChildren(parent.id())).thenReturn(List.of());
    assertTrue(SubagentJobs.read(tx, parent).isEmpty());
    verify(store, never()).loadChildJobFacts(any());
  }

  @Test
  void projectsJoinedIdentityCountsWaitingAndStoppingWithoutPerChildReads() {
    var tx = mock(HarnessStore.Transaction.class);
    var store = mock(JoinStore.class);
    var parent = mock(ThreadState.class);
    when(tx.joins()).thenReturn(store);
    when(parent.id()).thenReturn(UUID.randomUUID());
    var first = join(parent.id(), "Inspect");
    var second = join(parent.id(), "Review");
    when(store.loadIncompleteChildren(parent.id())).thenReturn(List.of(first, second));
    when(store.loadChildJobFacts(parent.id()))
        .thenReturn(
            List.of(
                new ChildJobFacts(
                    first.childThreadId(),
                    false,
                    "model-a",
                    null,
                    2,
                    3,
                    "read",
                    "{\"path\":\"src/  main\"}",
                    null),
                new ChildJobFacts(
                    second.childThreadId(), true, "model-b", null, 4, 5, null, null, 2)));
    var jobs = SubagentJobs.read(tx, parent);
    var job = jobs.getFirst();
    assertEquals(first.invocationId().toString(), job.jobId());
    assertEquals(first.childThreadId(), job.childThreadId());
    assertEquals(first.title(), job.title());
    assertEquals(first.toolCallId(), job.toolCallId());
    assertEquals(first.createdAt(), job.startedAt());
    assertEquals("model-a", job.model());
    assertEquals(2, job.turns());
    assertEquals(3, job.toolCalls());
    assertEquals("read: src/ main", job.activity());
    assertEquals(JobStatus.RUNNING, job.status());
    assertTrue(job.stoppable());
    assertEquals(JobStatus.STOPPING, jobs.get(1).status());
    assertFalse(jobs.get(1).stoppable());
    assertEquals(2, jobs.get(1).waitingJobs());
    verify(store).loadChildJobFacts(parent.id());
    verify(tx, never()).threads();
  }

  @Test
  void boundsActivityByCodePoints() {
    var tx = mock(HarnessStore.Transaction.class);
    var store = mock(JoinStore.class);
    var parent = mock(ThreadState.class);
    when(tx.joins()).thenReturn(store);
    when(parent.id()).thenReturn(UUID.randomUUID());
    var join = join(parent.id(), "Inspect");
    when(store.loadIncompleteChildren(parent.id())).thenReturn(List.of(join));
    when(store.loadChildJobFacts(parent.id()))
        .thenReturn(
            List.of(
                new ChildJobFacts(
                    join.childThreadId(),
                    false,
                    null,
                    null,
                    0,
                    0,
                    "read",
                    "{\"path\":\"" + "\uD83D\uDE00".repeat(201) + "\"}",
                    null)));
    assertEquals(
        "read: " + "\uD83D\uDE00".repeat(194), SubagentJobs.read(tx, parent).getFirst().activity());
  }

  private static ThreadJoin join(UUID parent, String title) {
    return new ThreadJoin(
        UUID.randomUUID(),
        "a".repeat(64),
        parent,
        UUID.randomUUID(),
        1,
        null,
        0,
        null,
        null,
        null,
        Instant.EPOCH,
        Instant.EPOCH,
        JoinDelivery.NOTIFY_PARENT,
        title,
        "call-" + title);
  }
}
