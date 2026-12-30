package fun.fengwk.kkstudio.harness.local;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** LocalAgent's private rows. Public history and Work are written through the Harness. */
public interface LocalExecutionStore {
  Optional<Execution> find(Long id);

  Optional<Execution> lock(Long id);

  List<Execution> forThread(Long threadId);

  /** Executions without a recorded terminal Entry. */
  List<Execution> openExecutions(Long threadId);

  /** 批量读取多个 Thread 的未结束的原生执行，各 Thread 内按 id 升序；默认逐个回退。 */
  default List<Execution> openExecutionsBatch(Collection<Long> threadIds) {
    return threadIds.stream().distinct().flatMap(id -> openExecutions(id).stream()).toList();
  }

  /** First live run projecting an open, unstopped step, in openExecutions order. */
  Optional<Long> activeStepRunId(Long threadId);

  void insert(Execution execution);

  void authorize(Long id, UUID daemonInstanceId, UUID routeGeneration);

  void accept(Long id);

  void closeStep(Long id, Long lastTurnEndEntryId);

  void advanceBatch(
      Long id, String epoch, long previousCursor, long cursor, String nativeSessionId);

  void end(Long id, Long terminalEntryId, String terminalStatus);

  void journal(Long id, String json);

  /** 删除已结束并确认退出的执行记录；调用方必须先删除对应的 durable_work。 */
  void delete(Long id);

  /** Records what a native subagent did, for viewing only. */
  void saveSubagent(Execution execution, LocalStepFrame.Subagent subagent);

  /**
   * Inserts one item, or replaces the item with the same index. An item whose subagent was never
   * announced, because the Daemon lost that event, is left out.
   */
  void saveSubagentItem(Long runId, LocalStepFrame.SubagentItem item);

  void markSubagentIncomplete(Long runId, String subagentId);

  Optional<Binding> binding(Long threadId);

  void bind(Binding binding);

  void unbind(Long threadId);

  void deleteThread(Long threadId);

  record Execution(
      Long id,
      Long sessionId,
      Long threadId,
      Long launchEntryId,
      Long environmentId,
      String plan,
      String journal,
      UUID daemonInstanceId,
      UUID routeGeneration,
      boolean accepted,
      String epoch,
      long cursor,
      String nativeSessionId,
      Long terminalEntryId,
      Long lastTurnEndEntryId,
      String terminalStatus) {}

  /**
   * Persisted admission fingerprint and reusable native session. Runtime and capability evidence
   * are parsed once from {@code preparation} when the binding is loaded.
   */
  record Binding(
      Long threadId,
      Long sessionId,
      Long actorId,
      Long agentId,
      Long environmentId,
      String cwd,
      String preparation,
      String configHash,
      Long head,
      String nativeSessionId,
      LocalRuntimeEvidence evidence) {
    public Binding(
        Long threadId,
        Long sessionId,
        Long actorId,
        Long agentId,
        Long environmentId,
        String cwd,
        String preparation,
        String configHash,
        Long head,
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

    public Binding advanceHead(Long end) {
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

    public Binding establishSession(Long end, String session) {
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
