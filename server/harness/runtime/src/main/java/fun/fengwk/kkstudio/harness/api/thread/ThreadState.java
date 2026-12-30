package fun.fengwk.kkstudio.harness.api.thread;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.session.Names;

import java.time.Instant;
import java.util.Objects;

/**
 * 持久化 Thread 当前状态。
 *
 * <p>持久化 Thread 自身拥有的字段：所属 Session、不可变父 Thread、creation request hash 身份键、head Entry cursor、Thread
 * 显示名称、执行根与根的 YOLO 开关、创建来源 {@link ThreadKind} 与仅压缩子 Thread 冻结的 {@code maxOutputTokens}、执行控制（{@link
 * ThreadExecutionControl}）、已被普通 INPUT 接纳的输入水位 {@code inputThroughSequence}（初值 0）、下一条 Command
 * sequence 以及对外可见的 snapshot version。{@code sessionId}、{@code parentThreadId}、{@code
 * creationRequestHash} 与 {@code createdAt} 创建后不可变； environment、open turn、execution epoch 与
 * processor lease 刻意省略，settings 事实从 {@code headEntryId} 处的 Entry 分支派生。
 *
 * <p>{@code parentThreadId} 是不可变父 Thread ID，建立执行关系树；根 Thread 为 {@code null}，不可指向自身。{@code
 * rootThreadId} 是不可变的执行根（根指向自身），供树锁与整树读取直接使用。{@code yoloEnabledBy} 只属于根：子代理恒为 null，其有效 YOLO
 * 由执行根的开关决定。执行控制只区分 {@code RUNNABLE / STOPPED}。
 *
 * <p>{@code inputThroughSequence} 是「已被普通 INPUT 接纳或确定性拒绝」的序号水位：它随历史、Command 应用坐标与 Invocation 在同
 * 一事务推进，不因 Stop、压缩或模型重试而倒退。{@code nextCommandSequence} 保留为下一条待分配 Command sequence。
 *
 * <p>所有 Thread 行变更都通过下方纯转换方法执行，并把 {@code version} 严格 +1。该版本是 Thread 结构与控制状态的 CAS / invalidation
 * cursor，不是完整快照的内容版本：Driver generation 的高频流式 checkpoint 可在同一 Thread version 内推进。Store 必须在每次 {@code
 * updateThread} 写入前调用 {@link #validateTransition}。
 */
public record ThreadState(
    Long id,
    Long sessionId,
    Long parentThreadId,
    Long headEntryId,
    String creationRequestHash,
    String name,
    Long rootThreadId,
    Long yoloEnabledBy,
    ThreadKind kind,
    Integer maxOutputTokens,
    ThreadExecutionControl executionControl,
    long inputThroughSequence,
    long nextCommandSequence,
    long version,
    Instant createdAt,
    Instant updatedAt) {

  public ThreadState {
    if (id != null && id <= 0) {
      throw new IllegalArgumentException("id must be positive");
    }
    if (sessionId != null && sessionId <= 0) {
      throw new IllegalArgumentException("sessionId must be positive");
    }
    if (parentThreadId != null && parentThreadId <= 0) {
      throw new IllegalArgumentException("parentThreadId must be positive");
    }
    if (headEntryId != null && headEntryId <= 0) {
      throw new IllegalArgumentException("headEntryId must be positive");
    }
    if (rootThreadId != null && rootThreadId <= 0) {
      throw new IllegalArgumentException("rootThreadId must be positive");
    }
    if (yoloEnabledBy != null && yoloEnabledBy <= 0) {
      throw new IllegalArgumentException("yoloEnabledBy must be positive");
    }
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(sessionId, "sessionId");
    if (parentThreadId != null && parentThreadId.equals(id)) {
      throw new IllegalArgumentException("parentThreadId must not equal id");
    }
    Objects.requireNonNull(headEntryId, "headEntryId");
    Objects.requireNonNull(kind, "kind");
    if ((kind == ThreadKind.USER) != (creationRequestHash != null)) {
      throw new IllegalArgumentException("only USER threads carry creationRequestHash");
    }
    if (creationRequestHash != null) {
      creationRequestHash = Sha256.requireHex(creationRequestHash, "creationRequestHash");
    }
    name = Names.normalize(name);
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    if ((parentThreadId == null) != rootThreadId.equals(id)) {
      throw new IllegalArgumentException("only a thread without parent is its own execution root");
    }
    if (yoloEnabledBy != null && parentThreadId != null) {
      throw new IllegalArgumentException("only an execution root carries the yolo switch");
    }
    if ((kind == ThreadKind.COMPACTION) != (maxOutputTokens != null)) {
      throw new IllegalArgumentException("only COMPACTION threads carry maxOutputTokens");
    }
    if (maxOutputTokens != null && maxOutputTokens <= 0) {
      throw new IllegalArgumentException("maxOutputTokens must be positive");
    }
    if (kind == ThreadKind.USER && parentThreadId != null) {
      throw new IllegalArgumentException("a user-created thread cannot have a parent");
    }
    Objects.requireNonNull(executionControl, "executionControl");
    if (inputThroughSequence < 0) {
      throw new IllegalArgumentException("inputThroughSequence must not be negative");
    }
    if (inputThroughSequence >= nextCommandSequence) {
      throw new IllegalArgumentException(
          "inputThroughSequence must be less than nextCommandSequence");
    }
    if (nextCommandSequence < 1) {
      throw new IllegalArgumentException("nextCommandSequence must start at 1");
    }
    if (version < 0) {
      throw new IllegalArgumentException("version must not be negative");
    }
    createdAt = Objects.requireNonNull(createdAt, "createdAt");
    updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
  }

  /** Only this explicit transition may change a public branch name. */
  public ThreadState renameBranch(String value, Instant now) {
    if (kind != ThreadKind.USER || parentThreadId != null) {
      throw new IllegalArgumentException("only a public branch can be renamed");
    }
    String normalized = Names.normalize(value);
    if (name.equals(normalized)) {
      return this;
    }
    return new ThreadState(
        id,
        sessionId,
        parentThreadId,
        headEntryId,
        creationRequestHash,
        normalized,
        rootThreadId,
        yoloEnabledBy,
        kind,
        maxOutputTokens,
        executionControl,
        inputThroughSequence,
        nextCommandSequence,
        Math.addExact(version, 1L),
        createdAt,
        now.isBefore(updatedAt) ? updatedAt : now);
  }

  /** 只有压缩子 Thread 禁止自动压缩。 */
  public boolean allowsAutoCompaction() {
    return kind != ThreadKind.COMPACTION;
  }

  /** Returns whether this thread has YOLO enabled. */
  public boolean yoloEnabled() {
    return yoloEnabledBy != null;
  }

  /**
   * 校验 {@code next} 是存储行 {@code stored} 的合法迁移：identity（id / sessionId / parentThreadId /
   * rootThreadId / kind / maxOutputTokens / creationRequestHash / createdAt）不可变，{@code headEntryId}
   * / {@code inputThroughSequence} / {@code nextCommandSequence} / {@code version} / {@code
   * updatedAt} 不允许回退，任何 Thread 行变更都会把 {@code version} 严格 +1。exact replay 一律被接受。
   */
  public static void validateTransition(ThreadState stored, ThreadState next) {
    Objects.requireNonNull(stored, "stored");
    Objects.requireNonNull(next, "next");
    if (stored.equals(next)) {
      return;
    }
    if (!stored.id().equals(next.id())) {
      throw new IllegalArgumentException("thread id must not change");
    }
    if (!stored.sessionId().equals(next.sessionId())) {
      throw new IllegalArgumentException("thread sessionId must not change");
    }
    if (!Objects.equals(stored.parentThreadId(), next.parentThreadId())) {
      throw new IllegalArgumentException("thread parentThreadId must not change");
    }
    if (!Objects.equals(stored.creationRequestHash(), next.creationRequestHash())) {
      throw new IllegalArgumentException("thread creationRequestHash must not change");
    }
    if (!stored.name().equals(next.name())) {
      throw new IllegalArgumentException("thread name must not change");
    }
    if (!stored.rootThreadId().equals(next.rootThreadId())) {
      throw new IllegalArgumentException("thread rootThreadId must not change");
    }
    if (stored.kind() != next.kind()) {
      throw new IllegalArgumentException("thread kind must not change");
    }
    if (!Objects.equals(stored.maxOutputTokens(), next.maxOutputTokens())) {
      throw new IllegalArgumentException("thread maxOutputTokens must not change");
    }
    if (!stored.createdAt().equals(next.createdAt())) {
      throw new IllegalArgumentException("thread createdAt must not change");
    }
    if (next.updatedAt().isBefore(stored.updatedAt())) {
      throw new IllegalArgumentException("updatedAt must not regress");
    }
    if (next.inputThroughSequence() < stored.inputThroughSequence()) {
      throw new IllegalArgumentException("inputThroughSequence must not regress");
    }
    if (next.nextCommandSequence() < stored.nextCommandSequence()) {
      throw new IllegalArgumentException("nextCommandSequence must not regress");
    }
    if (next.version() != Math.addExact(stored.version(), 1L)) {
      throw new IllegalArgumentException(
          "any thread state change must bump version by exactly one");
    }
  }

  /**
   * 在一个原子步骤中预留 {@code count} 条 Command sequence：{@code nextCommandSequence} 前进 {@code count}，{@code
   * version} 严格 +1；{@code count} 必须为正。执行控制与输入水位保持不变。
   */
  public ThreadState reserveCommandSequences(int count, Instant now) {
    if (count <= 0) {
      throw new IllegalArgumentException("count must be positive");
    }
    return copy(
        headEntryId,
        executionControl,
        inputThroughSequence,
        Math.addExact(nextCommandSequence, (long) count),
        now);
  }

  /**
   * Reserves one input on a Thread and marks it RUNNABLE; clearYolo is only allowed on execution
   * roots.
   */
  public ThreadState acceptInput(boolean clearYolo, Instant now) {
    if (clearYolo && parentThreadId != null) {
      throw new IllegalArgumentException("only an execution root can clear YOLO");
    }
    return copy(
        headEntryId,
        ThreadExecutionControl.RUNNABLE,
        inputThroughSequence,
        Math.addExact(nextCommandSequence, 1L),
        clearYolo ? null : yoloEnabledBy,
        now);
  }

  /**
   * 在一个原子步骤中推进 head Entry cursor，恒保留当前冻结的 YOLO runtime policy 与输入水位（不接受外部传入值，杜绝 terminal / resolver
   * 提交路径写入过期策略）；{@code version} 严格 +1。
   */
  public ThreadState advanceHead(Long headEntryId, Instant now) {
    return copy(
        Objects.requireNonNull(headEntryId, "headEntryId"),
        executionControl,
        inputThroughSequence,
        nextCommandSequence,
        now);
  }

  /**
   * 在一个原子步骤中同时推进 head Entry cursor 与输入水位：普通 INPUT 把已物化通知与 queued 输入的 cutoff、应用坐标、历史与 Invocation
   * 一起提交；{@code version} 严格 +1。
   */
  public ThreadState advanceHeadAndInputThroughSequence(
      Long headEntryId, long inputThroughSequence, Instant now) {
    if (inputThroughSequence < this.inputThroughSequence) {
      throw new IllegalArgumentException("inputThroughSequence must not regress");
    }
    return copy(
        Objects.requireNonNull(headEntryId, "headEntryId"),
        executionControl,
        inputThroughSequence,
        nextCommandSequence,
        now);
  }

  /** 停止父线程固化通知：同一 version 内预留序号、推进 head，并把输入水位覆盖到这些已物化通知。水位不得回退。 */
  public ThreadState reserveCommandSequencesAdvanceHeadAndInput(
      int count, Long headEntryId, long inputThroughSequence, Instant now) {
    if (count <= 0) {
      throw new IllegalArgumentException("count must be positive");
    }
    if (inputThroughSequence < this.inputThroughSequence) {
      throw new IllegalArgumentException("inputThroughSequence must not regress");
    }
    return copy(
        Objects.requireNonNull(headEntryId, "headEntryId"),
        executionControl,
        inputThroughSequence,
        Math.addExact(nextCommandSequence, (long) count),
        now);
  }

  /**
   * 根控制面更新自身的 YOLO 开关：head / 水位 / nextCommandSequence 不变，{@code version} 严格 +1。只有执行根 （{@code
   * parentThreadId} 为 null）拥有独立开关；子代理的有效开关取自执行根，调用方负责在 version CAS 之前先做「值相同即 no-op」判断。
   */
  public ThreadState setRootYolo(Long yoloEnabledBy, Instant now) {
    if (parentThreadId != null) {
      throw new IllegalArgumentException("only an execution root owns a yolo switch");
    }
    return copy(
        headEntryId,
        executionControl,
        inputThroughSequence,
        nextCommandSequence,
        yoloEnabledBy,
        now);
  }

  /** 显式把对外可见的 snapshot version +1，不修改其他 durable 字段。 */
  public ThreadState touchVersion(Instant now) {
    return copy(headEntryId, executionControl, inputThroughSequence, nextCommandSequence, now);
  }

  private ThreadState copy(
      Long headEntryId,
      ThreadExecutionControl executionControl,
      long inputThroughSequence,
      long nextCommandSequence,
      Instant now) {
    return copy(
        headEntryId,
        executionControl,
        inputThroughSequence,
        nextCommandSequence,
        yoloEnabledBy,
        now);
  }

  private ThreadState copy(
      Long headEntryId,
      ThreadExecutionControl executionControl,
      long inputThroughSequence,
      long nextCommandSequence,
      Long yoloEnabledBy,
      Instant now) {
    ThreadState next =
        new ThreadState(
            id,
            sessionId,
            parentThreadId,
            headEntryId,
            creationRequestHash,
            name,
            rootThreadId,
            yoloEnabledBy,
            kind,
            maxOutputTokens,
            executionControl,
            inputThroughSequence,
            nextCommandSequence,
            Math.addExact(version, 1L),
            createdAt,
            now.isBefore(updatedAt) ? updatedAt : now);
    validateTransition(this, next);
    return next;
  }
}
