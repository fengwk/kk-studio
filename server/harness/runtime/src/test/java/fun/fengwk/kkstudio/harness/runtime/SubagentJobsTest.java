package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.JoinStore;

import java.time.Instant;
import java.util.List;

class SubagentJobsTest {
  @Test
  void noJobsDoesNotReadDisplayFacts() {
    var tx = mock(HarnessStore.Transaction.class);
    var store = mock(JoinStore.class);
    var parent = mock(ThreadState.class);
    when(tx.joins()).thenReturn(store);
    when(parent.id()).thenReturn(TestIds.id(25001L));
    when(store.loadIncompleteChildren(parent.id())).thenReturn(List.of());
    assertTrue(SubagentJobs.read(tx, parent, new DriverRegistry()).isEmpty());
    verify(store, never()).loadChildJobFacts(any());
  }

  @Test
  void projectsJoinedIdentityCountsAndStoppingWithoutActivityReads() {
    var tx = mock(HarnessStore.Transaction.class);
    var store = mock(JoinStore.class);
    var parent = mock(ThreadState.class);
    when(tx.joins()).thenReturn(store);
    when(parent.id()).thenReturn(TestIds.id(25002L));
    var first = join(parent.id(), 1L, "Inspect");
    var second = join(parent.id(), 2L, "Review");
    when(store.loadIncompleteChildren(parent.id())).thenReturn(List.of(first, second));
    when(store.loadChildJobFacts(parent.id()))
        .thenReturn(
            List.of(
                new ChildJobFacts(
                    first.childThreadId(), false, 2, 3, "read", "{\"path\":\"src/  main\"}", 0, 0),
                new ChildJobFacts(second.childThreadId(), true, 4, 5, null, null, 0, 0)));
    var jobs = SubagentJobs.read(tx, parent, new DriverRegistry());
    var job = jobs.getFirst();
    assertEquals(first.invocationId().toString(), job.jobId());
    assertEquals(first.childThreadId(), job.childThreadId());
    assertEquals(first.title(), job.title());
    assertEquals(first.toolCallId(), job.toolCallId());
    assertEquals(first.createdAt(), job.startedAt());
    assertNull(job.model());
    assertEquals(2, job.turns());
    assertEquals(3, job.toolCalls());
    assertEquals("read: src/ main", job.activity());
    assertEquals(JobStatus.RUNNING, job.status());
    assertTrue(job.stoppable());
    assertEquals(JobStatus.STOPPING, jobs.get(1).status());
    assertFalse(jobs.get(1).stoppable());
    assertNull(jobs.get(1).waitingJobs());
    verify(store).loadChildJobFacts(parent.id());
    verify(tx, never()).threads();
  }

  @Test
  void boundsActivityByCodePoints() {
    var tx = mock(HarnessStore.Transaction.class);
    var store = mock(JoinStore.class);
    var parent = mock(ThreadState.class);
    when(tx.joins()).thenReturn(store);
    when(parent.id()).thenReturn(TestIds.id(25003L));
    var join = join(parent.id(), 1L, "Inspect");
    when(store.loadIncompleteChildren(parent.id())).thenReturn(List.of(join));
    when(store.loadChildJobFacts(parent.id()))
        .thenReturn(
            List.of(
                new ChildJobFacts(
                    join.childThreadId(),
                    false,
                    0,
                    0,
                    "read",
                    "{\"path\":\"" + "\uD83D\uDE00".repeat(201) + "\"}",
                    0,
                    0)));
    assertEquals(
        "read: " + "\uD83D\uDE00".repeat(194),
        SubagentJobs.read(tx, parent, new DriverRegistry()).getFirst().activity());
  }

  private static ThreadJoin join(Long parent, long sequence, String title) {
    return new ThreadJoin(
        TestIds.id(25100L + sequence),
        parent,
        TestIds.id(25200L + sequence),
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
