package fun.fengwk.kkstudio.harness.local;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** LocalAgent's private rows. Public history and Work are written through the Harness. */
public interface LocalExecutionStore {
  Optional<Execution> find(UUID id);

  Optional<Execution> lock(UUID id);

  List<Execution> forThread(UUID threadId);

  /** Executions without a recorded terminal Entry. */
  List<Execution> openExecutions(UUID threadId);

  /** 批量读取多个 Thread 的未结束的原生执行，各 Thread 内按 id 升序；默认逐个回退。 */
  default List<Execution> openExecutionsBatch(Collection<UUID> threadIds) {
    return threadIds.stream().distinct().flatMap(id -> openExecutions(id).stream()).toList();
  }

  /** First live run projecting an open, unstopped step, in openExecutions order. */
  Optional<UUID> activeStepRunId(UUID threadId);

  void insert(Execution execution);

  void authorize(UUID id, UUID daemonInstanceId, UUID routeGeneration);

  void accept(UUID id);

  void closeStep(UUID id, UUID lastTurnEndEntryId);

  void advanceBatch(
      UUID id, String epoch, long previousCursor, long cursor, String nativeSessionId);

  void end(UUID id, UUID terminalEntryId, String terminalStatus);

  void journal(UUID id, String json);

  /** 删除已结束并确认退出的执行记录；调用方必须先删除对应的 durable_work。 */
  void delete(UUID id);

  /** Records what a native subagent did, for viewing only. */
  void saveSubagent(Execution execution, LocalStepFrame.Subagent subagent);

  /**
   * Inserts one item, or replaces the item with the same index. An item whose subagent was never
   * announced, because the Daemon lost that event, is left out.
   */
  void saveSubagentItem(UUID runId, LocalStepFrame.SubagentItem item);

  void markSubagentIncomplete(UUID runId, String subagentId);

  Optional<Binding> binding(UUID threadId);

  void bind(Binding binding);

  void unbind(UUID threadId);

  void deleteThread(UUID threadId);

  record Execution(
      UUID id,
      UUID sessionId,
      UUID threadId,
      UUID launchEntryId,
      UUID environmentId,
      String plan,
      String journal,
      UUID daemonInstanceId,
      UUID routeGeneration,
      boolean accepted,
      String epoch,
      long cursor,
      String nativeSessionId,
      UUID terminalEntryId,
      UUID lastTurnEndEntryId,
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
