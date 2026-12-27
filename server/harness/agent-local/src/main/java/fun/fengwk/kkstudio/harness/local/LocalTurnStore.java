package fun.fengwk.kkstudio.harness.local;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** LocalAgent's private rows. Public history and Work are written through the Harness. */
public interface LocalTurnStore {
  Optional<Turn> find(UUID id);

  Optional<Turn> lock(UUID id);

  List<Turn> forThread(UUID threadId);

  /** Turns without a recorded end Entry. */
  List<Turn> openTurns(UUID threadId);

  /** 批量读取多个 Thread 的未结束 Turn，各 Thread 内按 id 升序；默认逐个回退。 */
  default List<Turn> openTurnsBatch(Collection<UUID> threadIds) {
    return threadIds.stream().distinct().flatMap(id -> openTurns(id).stream()).toList();
  }

  /** First live run projecting an open, unstopped step, in openTurns order. */
  Optional<UUID> activeStepRunId(UUID threadId);

  void insert(Turn turn);

  void authorize(UUID id, UUID daemonInstanceId, UUID routeGeneration);

  void accept(UUID id);

  void closeStep(UUID id, UUID endEntryId);

  void advanceBatch(
      UUID id, String epoch, long previousCursor, long cursor, String nativeSessionId);

  void end(UUID id, UUID endEntryId, String terminalStatus);

  void journal(UUID id, String json);

  /** 删除已结束并确认退出的执行记录；调用方必须先删除对应的 durable_work。 */
  void delete(UUID id);

  Optional<Binding> binding(UUID threadId);

  void bind(Binding binding);

  void unbind(UUID threadId);

  void deleteThread(UUID threadId);

  record Turn(
      UUID id,
      UUID sessionId,
      UUID threadId,
      UUID startEntryId,
      UUID environmentId,
      String plan,
      String journal,
      UUID daemonInstanceId,
      UUID routeGeneration,
      boolean accepted,
      String epoch,
      long cursor,
      String nativeSessionId,
      UUID endEntryId,
      UUID lastStepEntryId,
      String terminalStatus) {}

  /**
   * Persisted admission fingerprint and reusable native session. Runtime and capability evidence
   * are parsed once from {@code preparation} when the binding is loaded.
   */
  record Binding(
      UUID threadId,
      UUID sessionId,
      UUID actorId,
      UUID agentId,
      UUID environmentId,
      String cwd,
      String preparation,
      String configHash,
      UUID head,
      String nativeSessionId,
      LocalRuntimeEvidence evidence) {
    public Binding(
        UUID threadId,
        UUID sessionId,
        UUID actorId,
        UUID agentId,
        UUID environmentId,
        String cwd,
        String preparation,
        String configHash,
        UUID head,
        String nativeSessionId) {
      this(
          threadId,
          sessionId,
          actorId,
          agentId,
          environmentId,
          cwd,
          preparation,
          configHash,
          head,
          nativeSessionId,
          LocalRuntimeEvidence.fromPreparation(preparation));
    }

    public Binding {
      Objects.requireNonNull(evidence, "evidence");
    }

    public String runtime() {
      return evidence.runtime();
    }

    public LocalRuntimeEvidence evidence() {
      return evidence;
    }

    public Binding advanceHead(UUID end) {
      return new Binding(
          threadId,
          sessionId,
          actorId,
          agentId,
          environmentId,
          cwd,
          preparation,
          configHash,
          end,
          nativeSessionId,
          evidence);
    }

    public Binding establishSession(UUID end, String session) {
      return new Binding(
          threadId,
          sessionId,
          actorId,
          agentId,
          environmentId,
          cwd,
          preparation,
          configHash,
          end,
          session,
          evidence);
    }

    public Binding clearSession() {
      return new Binding(
          threadId,
          sessionId,
          actorId,
          agentId,
          environmentId,
          cwd,
          preparation,
          configHash,
          null,
          null,
          evidence);
    }
  }
}
