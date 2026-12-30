package fun.fengwk.kkstudio.harness.builtin.store.testing;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelAttemptMaterialization;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Builtin 私有模型视图的内存实现：与 Runtime 事务共享同一 driver row 快照、数据库时钟与锁阶梯。
 *
 * <p>Model 行存放在 {@link InMemoryHarnessTransaction} 的 driver row 区域，因此与核心共享回滚。
 *
 * <p>Builtin-specific 校验由本类实现：新 ModelInvocation 只能 READY / attempt=0 插入，保持 {@code (thread,
 * turnStartEntryId)} 唯一、requestHeadEntryId 等于 Thread 当前 head、turnStartEntryId 位于 requestHead 的
 * EntryPath 且 owner 匹配；resultEntryId 必须是同一 turn 的 ASSISTANT / ASSISTANT_ERROR / ASSISTANT_ABORTED
 * descendant 且全局唯一； update 走 ModelInvocation transition validation，delete 拒绝仍有 tool invocation
 * children 的模型行。核心 Store 不实现这些约束， 只提供 driver row 快照与 owner 关联。
 */
final class InMemoryBuiltinModelStore implements BuiltinStore {

  private final InMemoryHarnessTransaction tx;

  InMemoryBuiltinModelStore(InMemoryHarnessTransaction tx) {
    this.tx = Objects.requireNonNull(tx, "tx");
  }

  @Override
  public Optional<ModelInvocation> findModelInvocation(Long id) {
    return find(id);
  }

  @Override
  public Optional<ModelInvocation> lockModelInvocation(Long id) {
    return lock(id);
  }

  @Override
  public Optional<GenerationAttempt> generationAttempt(
      Long threadId, Long turnStartEntryId, Long headEntryId) {
    return findModelInvocationByTurn(threadId, turnStartEntryId)
        .filter(
            model ->
                model.requestHeadEntryId().equals(headEntryId) && model.resultEntryId() == null)
        .map(
            model ->
                new GenerationAttempt(
                    model.id(),
                    model.attempt(),
                    model.status().generationStatus(!model.failedAttempts().isEmpty())));
  }

  @Override
  public Optional<ModelInvocation> findModelInvocationByTurn(Long threadId, Long turnStartEntryId) {
    return findByTurn(threadId, turnStartEntryId);
  }

  @Override
  public List<ModelInvocation> findModelInvocationsByThread(Long threadId) {
    return findByThread(threadId);
  }

  @Override
  public void insertModelInvocation(ModelInvocation invocation) {
    insert(invocation);
  }

  @Override
  public void updateModelInvocation(ModelInvocation invocation) {
    update(invocation);
  }

  @Override
  public void deleteModelInvocation(Long modelInvocationId) {
    delete(modelInvocationId);
  }

  Optional<ModelInvocation> find(Long id) {
    return tx.findDriverRow(id).map(ModelInvocation.class::cast);
  }

  Optional<ModelInvocation> lock(Long id) {
    return tx.lockDriverRow(id).map(ModelInvocation.class::cast);
  }

  Optional<ModelInvocation> findByTurn(Long threadId, Long turnStartEntryId) {
    for (Object row : tx.driverRows().values()) {
      if (row instanceof ModelInvocation invocation
          && invocation.threadId().equals(threadId)
          && invocation.turnStartEntryId().equals(turnStartEntryId)) {
        return Optional.of(invocation);
      }
    }
    return Optional.empty();
  }

  void insert(ModelInvocation invocation) {
    Objects.requireNonNull(invocation, "invocation");
    MillisecondTime.requireMillisecondPrecision(invocation.createdAt());
    MillisecondTime.requireMillisecondPrecision(invocation.updatedAt());
    if (tx.findDriverRow(invocation.id()).isPresent()) {
      throw new IllegalArgumentException("duplicate model invocation id " + invocation.id());
    }
    requireUniqueModelTurn(invocation);
    ThreadState thread =
        tx.threads()
            .find(invocation.threadId())
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "thread " + invocation.threadId() + " does not exist"));
    tx.requireThreadLocked(invocation.threadId());
    Entry turnStart =
        tx.entries()
            .find(invocation.turnStartEntryId())
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "entry " + invocation.turnStartEntryId() + " does not exist"));
    if (!(turnStart.payload() instanceof TurnStartPayload start)) {
      throw new IllegalArgumentException("turnStartEntryId must reference a TURN_START entry");
    }
    if (!start.ownerThreadId().equals(invocation.threadId())) {
      throw new IllegalArgumentException(
          "turn start ownerThreadId must equal the model invocation threadId");
    }
    if (invocation.status() != ModelInvocationStatus.READY || invocation.attempt() != 0) {
      throw new IllegalArgumentException("new model invocations must be READY with attempt 0");
    }
    if (!thread.headEntryId().equals(invocation.requestHeadEntryId())) {
      throw new IllegalArgumentException(
          "requestHeadEntryId must equal the current thread head entry");
    }
    requireValidModelBranch(invocation);
    requireValidModelResultEntry(invocation);
    tx.insertDriverRow(invocation.id(), invocation.threadId(), invocation);
  }

  void update(ModelInvocation invocation) {
    Objects.requireNonNull(invocation, "invocation");
    MillisecondTime.requireMillisecondPrecision(invocation.createdAt());
    MillisecondTime.requireMillisecondPrecision(invocation.updatedAt());
    tx.requireDriverRowLocked(invocation.id());
    ModelInvocation stored =
        tx.findDriverRow(invocation.id())
            .map(ModelInvocation.class::cast)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "model invocation " + invocation.id() + " does not exist"));
    ModelInvocation.validateTransition(stored, invocation);
    requireValidModelResultEntry(invocation);
    if (stored.resultEntryId() == null && invocation.resultEntryId() != null) {
      ModelAttemptMaterialization.validate(
          stored, invocation, tx.entries().loadPath(invocation.resultEntryId()));
    }
    tx.updateDriverRow(invocation.id(), invocation);
  }

  void delete(Long modelInvocationId) {
    ModelInvocation model =
        tx.findDriverRow(modelInvocationId)
            .map(ModelInvocation.class::cast)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "model invocation " + modelInvocationId + " does not exist"));
    tx.requireDriverRowLocked(modelInvocationId);
    ThreadState thread =
        tx.threads()
            .find(model.threadId())
            .orElseThrow(() -> new IllegalArgumentException("thread does not exist"));
    int pageSize = 1000;
    Long cursor = null;
    while (true) {
      List<Entry> page = tx.entries().loadPageBySession(thread.sessionId(), cursor, pageSize);
      for (Entry entry : page) {
        for (ToolInvocation tool : tx.tools().loadByAssistantEntry(entry.id())) {
          if (tool.threadId().equals(model.threadId())
              && tool.turnStartEntryId().equals(model.turnStartEntryId())) {
            throw new IllegalArgumentException(
                "model invocation " + modelInvocationId + " has tool invocation children");
          }
        }
      }
      if (page.size() < pageSize) {
        break;
      }
      cursor = page.getLast().id();
    }
    tx.deleteDriverRow(modelInvocationId);
  }

  /** 指定 Thread 的 model 行，按 Long 升序。 */
  List<ModelInvocation> findByThread(Long threadId) {
    return rows().stream()
        .filter(model -> model.threadId().equals(threadId))
        .sorted(Comparator.comparing(ModelInvocation::id))
        .toList();
  }

  /** 当前快照内已提交的 model 行，按 driver row 的迭代顺序返回。 */
  List<ModelInvocation> rows() {
    List<ModelInvocation> rows = new ArrayList<>();
    for (Object row : tx.driverRows().values()) {
      if (row instanceof ModelInvocation invocation) {
        rows.add(invocation);
      }
    }
    return List.copyOf(rows);
  }

  private void requireValidModelBranch(ModelInvocation invocation) {
    EntryPath requestHeadPath = tx.entries().loadPath(invocation.requestHeadEntryId());
    boolean turnStartOnBasisPath =
        requestHeadPath.entries().stream()
            .anyMatch(entry -> entry.id().equals(invocation.turnStartEntryId()));
    if (!turnStartOnBasisPath) {
      throw new IllegalArgumentException(
          "turnStartEntryId must be on the requestHeadEntryId entry path");
    }
    ThreadState thread =
        tx.threads()
            .find(invocation.threadId())
            .orElseThrow(() -> new IllegalArgumentException("thread does not exist"));
    if (!thread.sessionId().equals(requestHeadPath.head().sessionId())) {
      throw new IllegalArgumentException("thread session must match the requestHead path session");
    }
  }

  private void requireUniqueModelTurn(ModelInvocation invocation) {
    for (Object row : tx.driverRows().values()) {
      if (row instanceof ModelInvocation existing
          && existing.threadId().equals(invocation.threadId())
          && existing.turnStartEntryId().equals(invocation.turnStartEntryId())) {
        throw new IllegalArgumentException(
            "model invocation already exists for thread "
                + invocation.threadId()
                + " turn "
                + invocation.turnStartEntryId());
      }
    }
  }

  private void requireValidModelResultEntry(ModelInvocation invocation) {
    Long resultEntryId = invocation.resultEntryId();
    if (resultEntryId == null) {
      return;
    }
    Entry result =
        tx.entries()
            .find(resultEntryId)
            .orElseThrow(
                () -> new IllegalArgumentException("entry " + resultEntryId + " does not exist"));
    if (!isModelResultEntry(result)) {
      throw new IllegalArgumentException(
          "model resultEntryId must reference an assistant, assistant-error or"
              + " assistant-aborted entry");
    }
    if (resultEntryId.equals(invocation.requestHeadEntryId())) {
      throw new IllegalArgumentException(
          "model result entry must be a strict descendant of the requestHead head entry");
    }
    EntryPath resultPath = tx.entries().loadPath(resultEntryId);
    boolean onBasisPath =
        resultPath.entries().stream()
            .anyMatch(entry -> entry.id().equals(invocation.requestHeadEntryId()));
    boolean sameTurnStart =
        resultPath.entries().stream()
            .anyMatch(entry -> entry.id().equals(invocation.turnStartEntryId()));
    if (!onBasisPath || !sameTurnStart) {
      throw new IllegalArgumentException(
          "model result entry must be on the requestHead path and in the same turn");
    }
    for (Object row : tx.driverRows().values()) {
      if (row instanceof ModelInvocation other
          && !other.id().equals(invocation.id())
          && Objects.equals(other.resultEntryId(), resultEntryId)) {
        throw new IllegalArgumentException(
            "model resultEntryId " + resultEntryId + " is already used");
      }
    }
  }

  private static boolean isModelResultEntry(Entry entry) {
    return switch (entry.payload().type()) {
      case ASSISTANT_ERROR, ASSISTANT_ABORTED -> true;
      case MESSAGE -> entry.payload() instanceof MessagePayload message
          && message.message().role() == AgentMessageRole.ASSISTANT;
      default -> false;
    };
  }
}
