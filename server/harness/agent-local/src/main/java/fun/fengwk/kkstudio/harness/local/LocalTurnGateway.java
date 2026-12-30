package fun.fengwk.kkstudio.harness.local;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Connection to an authenticated, currently READY Local execution host. */
public interface LocalTurnGateway {
  Optional<Connection> connect(Long environmentId);

  interface Connection {
    Route route();

    Snapshot exchange(Long runId, String requestId, Long executionId, Control control)
        throws IOException, InterruptedException;

    Stream subscribe(Long runId, Long executionId, String epoch, long cursor) throws IOException;
  }

  interface Stream extends AutoCloseable {
    Event read() throws IOException;

    void acknowledge(long cursor) throws IOException;

    void finish() throws IOException;

    @Override
    void close() throws IOException;
  }

  record Route(Long environmentId, UUID instance, UUID generation) {}

  record Authorization(
      Long executionId,
      Long controlId,
      UUID instance,
      UUID generation,
      long issuedAtMillis,
      boolean environmentOwner) {
    public boolean original(Route route) {
      return instance.equals(route.instance()) && generation.equals(route.generation());
    }
  }

  record Temp(UUID entryId, String filename) {}

  record Input(String text, List<Temp> entries) {
    public Input {
      entries = List.copyOf(entries);
    }
  }

  record PreparedPlan(
      LocalTurnPlan plan, Input input, String handoffPath, List<Temp> handoffEntries) {
    public PreparedPlan {
      handoffEntries = List.copyOf(handoffEntries);
    }
  }

  sealed interface Control permits Attach, Start, Abort, Answer, Approve, Steer, StopJob {}

  record Attach(Authorization authorization, String epoch, long cursor, boolean seal)
      implements Control {}

  /** {@code approvals} makes the native program ask before running tools, or refuse to start. */
  record Start(Authorization authorization, PreparedPlan plan, boolean approvals)
      implements Control {}

  record StopJob(String jobId) implements Control {}

  record Abort() implements Control {}

  record Answer(String question, String json, boolean receiptOnly) implements Control {}

  record Approve(String approvalId, boolean allow, String reason) implements Control {}

  record Steer(Input input, boolean receiptOnly) implements Control {}

  enum State {
    UNKNOWN,
    NOT_STARTED,
    ACCEPTED,
    RUNNING,
    LOGICAL_END,
    EXITED
  }

  enum History {
    UNAVAILABLE,
    COMPLETE,
    TRIMMED,
    EXPIRED,
    EPOCH_MISMATCH
  }

  enum NoStart {
    UNSPECIFIED,
    DEFINITIVE_REJECTION,
    SEALED,
    PRE_PROCESS_FAILURE
  }

  record Snapshot(
      State state,
      History history,
      String epoch,
      long ackedCursor,
      long lastCursor,
      String error,
      String receipt,
      String question,
      String terminal,
      boolean exited,
      NoStart noStart) {
    public boolean live() {
      return state == State.ACCEPTED || state == State.RUNNING;
    }

    public boolean transientError() {
      return switch (error) {
        case "BUSY", "UNAVAILABLE", "JOURNAL_UNAVAILABLE", "DELIVERY_PENDING" -> true;
        default -> false;
      };
    }
  }

  enum EventKind {
    RECORD,
    TERMINAL,
    EXIT
  }

  record Event(
      Long runId, String epoch, long cursor, EventKind kind, String json, boolean exited) {}
}
