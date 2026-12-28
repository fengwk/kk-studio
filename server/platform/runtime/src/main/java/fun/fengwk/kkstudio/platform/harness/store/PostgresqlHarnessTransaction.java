package fun.fengwk.kkstudio.platform.harness.store;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.CommandStore;
import fun.fengwk.kkstudio.harness.spi.store.EntryStore;
import fun.fengwk.kkstudio.harness.spi.store.ExecutionExitStore;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.JoinStore;
import fun.fengwk.kkstudio.harness.spi.store.SessionStore;
import fun.fengwk.kkstudio.harness.spi.store.ShellJobStore;
import fun.fengwk.kkstudio.harness.spi.store.StopReceiptStore;
import fun.fengwk.kkstudio.harness.spi.store.ThreadStore;
import fun.fengwk.kkstudio.harness.spi.store.ToolStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationChannel;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * PostgreSQL 事务核心：持有同一连接、数据库时钟、生命周期、锁阶梯、EntryPath 缓存与首个数据库故障。
 *
 * <p>九个聚合实现与 Driver 私有存储通过本核心共享 JDBC 原语与事务状态。核心不决定 Thread 下一步动作、重试策略或权限。
 *
 * <p><b>Transaction 线程约束：</b> 事务句柄严格由创建它的单线程独占（{@link #owner}），禁止跨线程传递或并发调用；每次操作前均通过 {@link
 * #checkOpen()} 校验 调用线程身份与活跃状态，已关闭或跨线程调用直接抛出 {@link IllegalStateException}。
 *
 * <p><b>首个数据库故障 poisoning 防护：</b> 事务内任何底层 JDBC 操作捕获的 {@link DataAccessException} 或数据完整性违规均通过 {@link
 * #remember(RuntimeException)} 记录到 {@link #databaseFailure} 字段中，并原样抛出。若外层代码未中断执行，在事务提交前 {@link
 * #rethrowDatabaseFailure()} 将强制重新抛出该首个故障，阻断脏状态提交。
 *
 * <p><b>锁阶梯：</b> 受控业务行锁遵守以下顺序；树锁与 Join 准入锁先于业务行锁：
 *
 * <pre>{@code
 * SESSION -> THREAD -> COMMAND -> DRIVER -> TOOL -> WORK
 * }</pre>
 *
 * <p>同阶顺序与树内 Command 回写例外由 {@link PostgresqlHarnessLocks} 守护，聚合 SQL 通过稳定 ORDER BY 获取批量锁；该防御不替代
 * PostgreSQL 的死锁检测与回滚。
 *
 * <p>{@link PostgresqlEntryStore} 负责缓存命中、递归读取、追加派生与 Session 删除驱逐；窄投影绝不写入完整路径缓存。 本核心在 {@link
 * #close()} 清空缓存，使所有聚合视图同时失效。
 *
 * <p>{@link PostgresqlWorkStore} 负责环境路由围栏、claim、lease 与最终 wake-version 围栏； 这些操作与 Processor
 * 的业务事实共享本核心的事务连接，失败必须整体回滚。
 */
public final class PostgresqlHarnessTransaction implements HarnessStore.Transaction {

  static final Comparator<ThreadCommand> COMMAND_LOCK_ORDER =
      Comparator.comparing(ThreadCommand::threadId, UuidOrder.COMPARATOR)
          .thenComparingLong(ThreadCommand::sequence);

  static final Comparator<ToolInvocation> TOOL_LOCK_ORDER =
      Comparator.comparing(ToolInvocation::assistantEntryId, UuidOrder.COMPARATOR)
          .thenComparingInt(ToolInvocation::callIndex)
          .thenComparing(ToolInvocation::id, UuidOrder.COMPARATOR);

  static final Comparator<WorkTarget> WORK_LOCK_ORDER =
      Comparator.comparingInt((WorkTarget target) -> target.type().rank())
          .thenComparing(target -> target.type().value())
          .thenComparing(WorkTarget::id, UuidOrder.COMPARATOR);

  /** 全局 Join 准入锁的两个 int 键（"{@code kkST}"/"{@code join}"）：与 tree 使用的单 bigint 键空间隔离。 */
  static final int JOIN_ADMISSION_LOCK_NAMESPACE = 0x6B6B5354;

  static final int JOIN_ADMISSION_LOCK_KEY = 0x6A6F696E;

  /** 同一 Session 内执行根（parent 为 null）名称唯一的部分唯一索引名：唯一命中它才映射为名称冲突。 */
  private static final String ROOT_THREAD_NAME_INDEX = "uk_harness_thread_root_name";

  /** 底层 Spring JdbcTemplate，绑定当前事务的数据库连接。 */
  private final JdbcTemplate jdbc;

  /** 外部注入的 UUID 生成器。 */
  private final Supplier<UUID> idGenerator;

  /** 事务内 EntryPath 正向局部缓存，避免重复递归 CTE 查询。 */
  private final Map<UUID, EntryPath> entryPathCache = new HashMap<>();

  /** 创建本事务 handle 的宿主线程，用于严格守护单线程约束。 */
  private final Thread owner = Thread.currentThread();

  /** 记录事务生命周期内发生的首个数据库异常（poisoning），用于在完成前强制重抛。 */
  private RuntimeException databaseFailure;

  /** 事务 handle 关闭状态标识。 */
  private boolean closed;

  /** 本事务首次读取的数据库时间；之后的 {@link #now()} 返回同一值。 */
  private Instant transactionNow;

  private final PostgresqlHarnessLocks locks;
  private final Map<String, PostgresqlDriverStorageFactory> driverFactories;
  private final Map<WorkTargetType, String> workDrivers;
  private final Map<String, PostgresqlDriverWorkStorage> driverViews = new HashMap<>();
  private final NotificationBus notificationBus;
  private final WorkspaceCheckpointHook checkpointHook;

  PostgresqlHarnessTransaction(
      JdbcTemplate jdbc,
      Supplier<UUID> idGenerator,
      Map<String, PostgresqlDriverStorageFactory> driverFactories,
      Map<WorkTargetType, String> workDrivers,
      PostgresqlHarnessLocks sharedLocks,
      NotificationBus notificationBus,
      WorkspaceCheckpointHook checkpointHook) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    this.locks = sharedLocks == null ? new PostgresqlHarnessLocks(this) : sharedLocks;
    this.locks.bind(this);
    this.driverFactories = driverFactories;
    this.workDrivers = workDrivers;
    this.notificationBus = Objects.requireNonNull(notificationBus, "notificationBus");
    this.checkpointHook = checkpointHook;
  }

  WorkspaceCheckpointHook checkpointHook() {
    return checkpointHook;
  }

  private final Set<UUID> workspaceWorkRequests = new TreeSet<>(UuidOrder.COMPARATOR);

  void addWorkspaceWorkRequest(UUID turnEndEntryId) {
    workspaceWorkRequests.add(turnEndEntryId);
  }

  Set<UUID> workspaceWorkRequests() {
    return workspaceWorkRequests;
  }

  /** 关闭事务 handle 并清空事务内 EntryPath 局部缓存。 */
  void close() {
    closed = true;
    entryPathCache.clear();
  }

  Map<UUID, EntryPath> entryPathCache() {
    return entryPathCache;
  }

  boolean isLocked(LockKey key) {
    return locks.isLocked(key);
  }

  boolean hasLockedTree(UUID rootThreadId) {
    return locks.hasLockedTree(rootThreadId);
  }

  void recordNewRootThreadLock(UUID threadId) {
    locks.recordNewRootThreadLock(threadId);
  }

  boolean hasLockedTrees() {
    return locks.hasLockedTrees();
  }

  void recordJoinedChildThreadLock(UUID threadId) {
    locks.recordJoinedChildThreadLock(threadId);
  }

  void lockTree(UUID rootThreadId) {
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    locks.lockTree(rootThreadId);
  }

  void lockJoinAdmission() {
    locks.lockJoinAdmission();
  }

  /** 若底层操作曾触发数据库异常，在此强制重新抛出该首个故障（poisoning），彻底阻断被破坏的事务继续提交。 */
  void rethrowDatabaseFailure() {
    if (databaseFailure != null) {
      throw databaseFailure;
    }
  }

  public Instant now() {
    checkOpen();
    if (transactionNow == null) {
      transactionNow = databaseNow();
    }
    return transactionNow;
  }

  @Override
  public ShellJobStore shellJobs() {
    checkOpen();
    return new PostgresqlShellJobStore(this);
  }

  @Override
  public long freezeAuthorizationEpoch() {
    checkOpen();
    return queryOne(
            """
            select date_trunc('milliseconds', statement_timestamp()) as now,
                   coalesce(pg_sequence_last_value('studio_authorization_epoch'), 0) as epoch
            """,
            (rs, row) -> {
              if (transactionNow == null) {
                transactionNow = rs.getTimestamp("now").toInstant();
              }
              return rs.getLong("epoch");
            })
        .orElseThrow();
  }

  public UUID nextId() {
    checkOpen();
    UUID id = idGenerator.get();
    if (id == null) {
      throw new IllegalStateException("id generator returned null");
    }
    return id;
  }

  public Entry requireExistingEntry(UUID entryId) {
    return entries
        .find(entryId)
        .orElseThrow(() -> new IllegalArgumentException("entry " + entryId + " does not exist"));
  }

  public TurnStartPayload requireTurnStartPayload(UUID entryId) {
    Entry turnStart = requireExistingEntry(entryId);
    if (!(turnStart.payload() instanceof TurnStartPayload payload)) {
      throw new IllegalArgumentException("turnStartEntryId must reference a TURN_START entry");
    }
    return payload;
  }

  boolean queryExists(String sql, UUID id) {
    return Boolean.TRUE.equals(queryForObject(sql, Boolean.class, id));
  }

  /** 读取数据库权威时间（毫秒精度），作为 Work lease 有效性与 deadline 的唯一时间域。 */
  Instant databaseNow() {
    return queryOne(
            "select date_trunc('milliseconds', statement_timestamp()) as now",
            (resultSet, rowNumber) -> resultSet.getTimestamp("now").toInstant())
        .orElseThrow(() -> new IllegalStateException("statement_timestamp returned no row"));
  }

  /** Thread 快照失效：payload 是 canonical Thread id，不带版本游标。 */
  public void notifyThreadSnapshotChanged(UUID threadId) {
    notifyChannel(HarnessNotificationChannel.THREAD_SNAPSHOT, threadId.toString());
  }

  /** 执行树失效：payload 为真实执行根 id；绝不伪造根 Thread 的 version。 */
  void notifyExecutionTree(UUID rootThreadId) {
    notifyChannel(HarnessNotificationChannel.THREAD_TREE, rootThreadId.toString());
  }

  /**
   * 待处理交互失效：payload 为真实执行根 id；来源 Thread 已不可解析时为空 payload，由 listener 全量 resync； 数据库故障与祖先链异常不在此吞掉。
   */
  public void notifyToolInteraction(UUID rootThreadId) {
    notifyChannel(
        HarnessNotificationChannel.TOOL_INTERACTION,
        rootThreadId == null ? "" : rootThreadId.toString());
  }

  /** 发布加入当前 JDBC 事务的 Harness 失效通知；提交后投递，回滚不投递。 */
  void notifyChannel(String channel, String payload) {
    try {
      notificationBus.publish(channel, payload);
    } catch (RuntimeException failure) {
      throw remember(failure);
    }
  }

  /** Thread 不可变的执行根；Thread 必须存在。 */
  UUID executionRootOfThread(UUID threadId) {
    return queryForObject(
        "select root_thread_id from harness_thread where id = ?", UUID.class, threadId);
  }

  /**
   * 沿 {@code harness_tool_invocation.thread_id} 定位来源 Thread，再解析真实执行根。
   *
   * <p>返回 {@code null} 仅表示来源 Thread 已不可解析（合法清理路径上来源行已删除），此时调用方以空 payload 触发 listener 全量 resync；
   * 数据库故障一律向上抛出，绝不吞成空 payload。
   */
  UUID executionRootOfToolInvocation(UUID toolInvocationId) {
    Optional<UUID> sourceThreadId =
        queryOne(
            """
            select i.thread_id
            from harness_tool_invocation i
            where i.id = ?
            """,
            (resultSet, rowNumber) -> resultSet.getObject("thread_id", UUID.class),
            toolInvocationId);
    return sourceThreadId.map(this::executionRootOfThread).orElse(null);
  }

  /** 仅等待审批/等待输入两种状态属于人工交互等待态。 */
  static boolean isWaitingInteraction(ToolInvocationStatus status) {
    return status == ToolInvocationStatus.WAITING_APPROVAL
        || status == ToolInvocationStatus.WAITING_INPUT;
  }

  /**
   * 只有冻结环境亲和性的 TOOL Work 影响快照里的环境等待 sidecar：按本地调用事实定点提示；交互失效保持原协议。 不在事务内读取环境状态；来源调用已不存在时保持静默，不广播全量
   * resync。
   */
  void notifyWorkChanged(WorkTarget target, EnvironmentId requiredEnvironmentId) {
    if (requiredEnvironmentId == null || !WorkTargetType.TOOL.equals(target.type())) {
      return;
    }
    toolInvocationThread(target.id())
        .ifPresent(
            threadId -> {
              notifyThreadSnapshotChanged(threadId);
              notifyToolInteraction(executionRootOfThread(threadId));
            });
  }

  private Optional<UUID> toolInvocationThread(UUID toolInvocationId) {
    return queryOne(
        "select thread_id from harness_tool_invocation where id = ?",
        (resultSet, rowNumber) -> resultSet.getObject("thread_id", UUID.class),
        toolInvocationId);
  }

  public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... arguments) {
    List<T> rows;
    try {
      rows = jdbc.query(sql, mapper, arguments);
    } catch (DataIntegrityViolationException error) {
      throw remember(integrityViolation(error));
    } catch (DataAccessException error) {
      throw remember(error);
    }
    if (rows.size() > 1) {
      throw new IllegalStateException("query expected at most one row but returned " + rows.size());
    }
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  public <T> List<T> queryList(String sql, RowMapper<T> mapper, Object... arguments) {
    try {
      return List.copyOf(jdbc.query(sql, mapper, arguments));
    } catch (DataIntegrityViolationException error) {
      throw remember(integrityViolation(error));
    } catch (DataAccessException error) {
      throw remember(error);
    }
  }

  public <T> T queryForObject(String sql, Class<T> requiredType, Object... arguments) {
    try {
      return jdbc.queryForObject(sql, requiredType, arguments);
    } catch (DataIntegrityViolationException error) {
      throw remember(integrityViolation(error));
    } catch (DataAccessException error) {
      throw remember(error);
    }
  }

  void batchUpdateJdbc(String sql, List<Object[]> rows) {
    try {
      jdbc.batchUpdate(sql, rows);
    } catch (DataIntegrityViolationException error) {
      throw remember(integrityViolation(error));
    } catch (DataAccessException error) {
      throw remember(error);
    }
  }

  public int updateJdbc(String sql, Object... arguments) {
    try {
      return jdbc.update(sql, arguments);
    } catch (DataIntegrityViolationException error) {
      throw remember(integrityViolation(error));
    } catch (DataAccessException error) {
      throw remember(error);
    }
  }

  /** 构造由 count 个 {@code ?} 组成的 JDBC 参数占位符列表，供可变长 IN 子句使用。 */
  public static String placeholders(int count) {
    StringBuilder sql = new StringBuilder(count * 3);
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sql.append(", ");
      }
      sql.append('?');
    }
    return sql.toString();
  }

  /** 记录事务内发生的首个数据库异常（poisoning），以防止脏状态下的继续执行或掩盖初始错误。 */
  <T extends RuntimeException> T remember(T failure) {
    if (databaseFailure == null) {
      databaseFailure = failure;
    }
    return failure;
  }

  static IllegalArgumentException integrityViolation(DataIntegrityViolationException error) {
    return new IllegalArgumentException("PostgreSQL integrity constraint violation", error);
  }

  /**
   * 仅当完整性冲突确由 root-name 部分唯一索引（{@link #ROOT_THREAD_NAME_INDEX}）触发时，才映射为 {@link
   * DomainException}（{@code THREAD_NAME_CONFLICT}）；其它完整性错误原样返回，保持既有 {@link
   * IllegalArgumentException} 语义，不吞掉、不误分类。事务已由 {@link #remember(RuntimeException)} 标记 poisoned，
   * 因此该冲突不会提交任何脏状态。
   */
  RuntimeException translateThreadNameConflict(ThreadState thread, RuntimeException error) {
    for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
      if (cause instanceof PSQLException psqlException) {
        ServerErrorMessage serverMessage = psqlException.getServerErrorMessage();
        if (serverMessage != null && ROOT_THREAD_NAME_INDEX.equals(serverMessage.getConstraint())) {
          return DomainException.conflict(
              HarnessConflictReason.THREAD_NAME_CONFLICT.name(),
              "thread name "
                  + thread.name()
                  + " is already used by an execution root in session "
                  + thread.sessionId(),
              error);
        }
        return error;
      }
    }
    return error;
  }

  /** 严格校验单线程约束与事务活跃状态：只有创建该 handle 的线程才可调用，且已关闭后拒绝执行。 */
  public void checkOpen() {
    if (Thread.currentThread() != owner) {
      throw new IllegalStateException("transaction handle may only be used by its owner thread");
    }
    if (closed) {
      throw new IllegalStateException("transaction is closed");
    }
  }

  void requireCanLockRank(LockRank rank, UUID commandThreadId) {
    locks.requireCanLockRank(rank, commandThreadId);
  }

  void requireCanLockRank(LockRank rank) {
    locks.requireCanLockRank(rank);
  }

  void requireCanLockThread(UUID threadId) {
    locks.requireCanLockThread(threadId);
  }

  void recordThreadLock(UUID threadId) {
    locks.recordThreadLock(threadId);
  }

  public void requireCanLock(LockKey key) {
    locks.requireCanLock(key);
  }

  public void lockResource(LockKey key) {
    locks.lockResource(key);
  }

  void requireCanLockTools(List<ToolInvocation> invocations) {
    locks.requireCanLockTools(invocations);
  }

  void lockTool(ToolInvocation invocation) {
    locks.lockTool(invocation);
  }

  void requireCanLockWork(WorkTarget target) {
    locks.requireCanLockWork(target);
  }

  boolean isInLockedTree(UUID threadId) {
    return locks.isInLockedTree(threadId);
  }

  void requireCanClaimWork() {
    locks.requireCanClaimWork();
  }

  void recordWorkLock(WorkTarget target) {
    locks.recordWorkLock(target);
  }

  public void requireLocked(LockKey key) {
    locks.requireLocked(key);
  }

  public static void requireSingleUpdate(int updated, String kind, Object id) {
    if (updated != 1) {
      throw new IllegalArgumentException(kind + " " + id + " does not exist");
    }
  }

  enum LockRank {
    SESSION,
    THREAD,
    COMMAND,
    DRIVER,
    TOOL,
    SHELL_JOB,
    WORK
  }

  /** 行锁 key；{@code ownerThreadId} 记录 COMMAND 行所属 Thread，用于同树例外判定。 */
  public record LockKey(LockRank rank, String key, UUID ownerThreadId) {
    static LockKey session(UUID id) {
      return new LockKey(LockRank.SESSION, "session:" + id, null);
    }

    public static LockKey thread(UUID id) {
      return new LockKey(LockRank.THREAD, "thread:" + id, null);
    }

    static LockKey command(UUID threadId, long sequence) {
      return new LockKey(LockRank.COMMAND, "command:" + threadId + ":" + sequence, threadId);
    }

    public static LockKey driver(UUID id) {
      return new LockKey(LockRank.DRIVER, "driver:" + id, null);
    }

    static LockKey shellJob(UUID id) {
      return new LockKey(LockRank.SHELL_JOB, "shell-job:" + id, null);
    }

    static LockKey tool(UUID id) {
      return new LockKey(LockRank.TOOL, "tool:" + id, null);
    }

    static LockKey work(WorkTarget target) {
      return new LockKey(LockRank.WORK, "work:" + target.type() + ":" + target.id(), null);
    }
  }

  private final PostgresqlSessionStore sessions = new PostgresqlSessionStore(this);

  @Override
  public SessionStore sessions() {
    checkOpen();
    return sessions;
  }

  private final PostgresqlEntryStore entries = new PostgresqlEntryStore(this);

  @Override
  public EntryStore entries() {
    checkOpen();
    return entries;
  }

  private final PostgresqlThreadStore threads = new PostgresqlThreadStore(this);

  @Override
  public ThreadStore threads() {
    checkOpen();
    return threads;
  }

  private final PostgresqlCommandStore commands = new PostgresqlCommandStore(this);

  @Override
  public CommandStore commands() {
    checkOpen();
    return commands;
  }

  private final PostgresqlToolStore tools = new PostgresqlToolStore(this);

  @Override
  public ToolStore tools() {
    checkOpen();
    return tools;
  }

  private final PostgresqlWorkStore work = new PostgresqlWorkStore(this);

  @Override
  public WorkStore work() {
    checkOpen();
    return work;
  }

  private final PostgresqlJoinStore joins = new PostgresqlJoinStore(this);

  @Override
  public JoinStore joins() {
    checkOpen();
    return joins;
  }

  private final PostgresqlStopReceiptStore stops = new PostgresqlStopReceiptStore(this);

  @Override
  public StopReceiptStore stops() {
    checkOpen();
    return stops;
  }

  private final PostgresqlExecutionExitStore exits = new PostgresqlExecutionExitStore(this);

  @Override
  public ExecutionExitStore exits() {
    checkOpen();
    return exits;
  }

  @Override
  public <T> T driverStorage(String driverId, Class<T> storageType) {
    Objects.requireNonNull(storageType, "storageType");
    T view = driverStorage(driverId).privateView(storageType);
    if (view instanceof HarnessStore.Transaction) {
      throw new IllegalArgumentException(
          "Driver private views cannot expose the Harness transaction");
    }
    return view;
  }

  PostgresqlDriverWorkStorage driverStorage(String driverId) {
    checkOpen();
    var factory = driverFactories.get(driverId);
    if (factory == null) {
      throw new IllegalArgumentException("Unknown Driver storage: " + driverId);
    }
    return driverViews.computeIfAbsent(
        driverId, ignored -> Objects.requireNonNull(factory.open().apply(this), "Driver storage"));
  }

  PostgresqlDriverWorkStorage driverWorkStorage(WorkTargetType type) {
    String driverId = workDrivers.get(type);
    if (driverId == null) {
      throw new IllegalArgumentException("No Driver storage for Work type: " + type.value());
    }
    return driverStorage(driverId);
  }
}
