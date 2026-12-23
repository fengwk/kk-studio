package fun.fengwk.kkstudio.harness.runtime.processor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.runtime.ShellJobs;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

class ShellJobSweepTest {
  @Test
  void scheduledPageFailureDoesNotDisableFutureRuns() {
    var store = mock(HarnessStore.class);
    when(store.transaction(any())).thenThrow(new IllegalStateException("database unavailable"));
    var sweep = new ShellJobSweep(store, mock(ShellJobs.class));
    sweep.sweep();
    sweep.sweep();
    verify(store, times(2)).transaction(any());
  }

  @Test
  void candidateFailureDoesNotPreventNextCandidateAndInterruptStopsBatch() {
    var store = mock(HarnessStore.class);
    var tx = mock(HarnessStore.Transaction.class, RETURNS_DEEP_STUBS);
    var job = mock(ShellJob.class);
    when(job.id()).thenReturn(UUID.randomUUID());
    when(job.threadId()).thenReturn(UUID.randomUUID());
    when(tx.now()).thenReturn(Instant.EPOCH);
    when(tx.shellJobs().loadOverdue(any(), anyInt())).thenReturn(List.of(job, job));
    when(tx.threads().lock(any())).thenThrow(new IllegalStateException("lock unavailable"));
    when(store.transaction(any()))
        .thenAnswer(
            call -> {
              Function<HarnessStore.Transaction, ?> body = call.getArgument(0);
              return body.apply(tx);
            });
    var sweep = new ShellJobSweep(store, mock(ShellJobs.class));
    sweep.sweep();
    verify(tx.threads(), times(2)).lock(job.threadId());
    Thread.currentThread().interrupt();
    try {
      sweep.sweep();
      verify(tx.threads(), times(2)).lock(job.threadId());
    } finally {
      Thread.interrupted();
    }
  }
}
