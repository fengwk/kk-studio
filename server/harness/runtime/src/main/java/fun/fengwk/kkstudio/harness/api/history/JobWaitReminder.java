package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.job.JobKind;

import java.util.List;
import java.util.Objects;

/** Snapshot of the direct jobs still running when a parent's wait reminder was delivered. */
public record JobWaitReminder(long elapsedMinutes, List<Item> jobs) {
  public JobWaitReminder {
    jobs = List.copyOf(jobs);
    if (elapsedMinutes < 0 || jobs.isEmpty()) {
      throw new IllegalArgumentException("wait reminder requires elapsed time and running jobs");
    }
  }

  public record Item(String id, JobKind kind, long elapsedMinutes, String title) {
    public Item {
      Objects.requireNonNull(kind, "kind");
      if (id == null || id.isBlank() || elapsedMinutes < 0) {
        throw new IllegalArgumentException("wait reminder job requires id and elapsed time");
      }
    }
  }
}
