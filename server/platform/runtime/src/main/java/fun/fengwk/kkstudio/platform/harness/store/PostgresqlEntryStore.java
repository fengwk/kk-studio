package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.spi.store.EntryStore;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Entry 聚合的 PostgreSQL 实现。 */
final class PostgresqlEntryStore implements EntryStore {

  private static final int FORK_BATCH_SIZE = 256;

  private final PostgresqlHarnessTransaction tx;

  /**
   * 单次不可变 EntryPath 递归读取 CTE：以指定 head 为起点沿父链回溯到 ROOT，按 {@code depth desc} 输出 ROOT 到 head 的有序 Entry。
   *
   * <p>父链由只追加写入、同 Session 复合外键与「非 ROOT 必有父、不得指向自身」约束保证终止于唯一 ROOT，因此不做环路检测。
   */
  private static final String LOAD_ENTRY_PATH =
      """
      with recursive entry_path as (
          select id, session_id, parent_entry_id, kind, payload, created_at, 1 as depth
          from harness_entry
          where id = ?
          union all
          select e.id, e.session_id, e.parent_entry_id, e.kind, e.payload, e.created_at, ep.depth + 1
          from harness_entry e
          join entry_path ep on e.id = ep.parent_entry_id
          where ep.parent_entry_id is not null
      )
      select id, session_id, parent_entry_id, kind, payload, created_at
      from entry_path
      order by depth desc
      """;

  /**
   * 单次增量回溯 CTE：从 head 沿父链向上，遇到游标或 ROOT 即停。
   *
   * <p>命中游标时只返回其后的节点，不含游标与 ROOT；走到 ROOT 时返回完整链。结果不回填完整路径缓存。
   */
  private static final String LOAD_ENTRY_SLICE =
      """
      with recursive entry_slice as (
          select id, session_id, parent_entry_id, kind, payload, created_at, 1 as depth
          from harness_entry
          where id = ?
          union all
          select parent.id, parent.session_id, parent.parent_entry_id, parent.kind, parent.payload,
                 parent.created_at, es.depth + 1
          from entry_slice es
          join lateral (
              select id, session_id, parent_entry_id, kind, payload, created_at
              from harness_entry
              where id = es.parent_entry_id
          ) parent on true
          where es.id is distinct from ?::bigint
            and es.kind <> 'ROOT'
      )
      select id, session_id, parent_entry_id, kind, payload, created_at
      from entry_slice
      order by depth desc
      """;

  /**
   * 窄查询递归 CTE：仅提取路径上的 ROOT、head、SETTINGS 及 TURN_START Entry。
   *
   * <p>用于解析 branch 生效 settings（等价于 {@link EntryPath#baseSettings()}）：递归仍遍历祖先链，但只返回决定 settings
   * 的必要节点， 减少结果传输与 Java 侧完整 EntryPath 物化，其结果绝不回填完整路径缓存。COMPACTION_START 的 settings 只描述压缩执行模型且不参与
   * branch settings 解析；安全边界上 append 的 SETTINGS 快照则与 TURN_START 一样参与解析。
   */
  private static final String LOAD_BRANCH_SETTINGS =
      """
      with recursive branch_settings_path as (
          select id, session_id, parent_entry_id, kind, payload, created_at, 0 as depth
          from harness_entry
          where id = ?
          union all
          select e.id, e.session_id, e.parent_entry_id, e.kind, e.payload, e.created_at, bsp.depth + 1
          from harness_entry e
          join branch_settings_path bsp on e.id = bsp.parent_entry_id
          where bsp.parent_entry_id is not null
      )
      select id, session_id, parent_entry_id, kind, payload, created_at
      from branch_settings_path
      where depth = 0
         or kind = 'ROOT'
         or kind = 'SETTINGS'
         or kind in ('TURN_START', 'NATIVE_LAUNCH')
      order by depth desc
      """;

  /**
   * 冷 current 的定位递归：只携带 id、parent、类型和停止所需的 payload 字段，不读取 payload 正文。
   *
   * <p>head、非控制锚点、open 或已关闭 Turn 引用、开放压缩锚点、以及最近真实 settings 齐备后立即停止。COMPACTION_START/END 是非 Turn
   * 边界，其开放区间不参与真实模型 Turn 分类。最终 join 只返回 head 与锚点行的完整列，按 depth 升序（head 在前），结果不回填完整路径缓存。
   */
  private static final String LOAD_CURRENT_BATCH =
      """
      with recursive current_anchor as (
          select
              v.head_id as query_head_id,
              cast(null as bigint) as id,
              v.head_id as parent_entry_id,
              -1 as depth,
              cast(null as bigint) as non_control_id,
              cast(null as bigint) as turn_id,
              cast(null as bigint) as compaction_id,
              cast(null as bigint) as settings_id,
              cast(null as bigint) as needed_ref,
              cast(null as bigint) as reference_id
          from (values %s) as v(head_id)
          union all
          select
              a.query_head_id,
              e.id,
              e.parent_entry_id,
              a.depth + 1,
              coalesce(
                  a.non_control_id,
                  case
                      when e.kind not in ('NOTIFICATION', 'SETTINGS', 'NATIVE_COMPACTION') then e.id
                  end
              ),
              coalesce(
                  a.turn_id,
                  case
                      when e.kind in ('TURN_START', 'TURN_END') then e.id
                  end
              ),
              coalesce(
                  a.compaction_id,
                  case
                      when e.kind in ('COMPACTION_START', 'COMPACTION_END') then e.id
                  end
              ),
              coalesce(
                  a.settings_id,
                  case
                      when e.kind in ('ROOT', 'SETTINGS', 'TURN_START', 'NATIVE_LAUNCH') then e.id
                  end
              ),
              coalesce(
                  a.needed_ref,
                  case
                      when a.non_control_id is null and e.kind = 'TURN_END'
                          then cast(e.payload ->> 'turnStartEntryId' as bigint)
                      when a.non_control_id is null and e.kind = 'COMPACTION_END'
                          then cast(e.payload ->> 'compactionStartEntryId' as bigint)
                  end
              ),
              coalesce(
                  a.reference_id,
                  case
                      when a.needed_ref is not null and e.id = a.needed_ref
                          and e.kind in ('TURN_START', 'COMPACTION_START')
                          then e.id
                  end
              )
          from current_anchor a
          join lateral (
              select id, parent_entry_id, kind, payload from harness_entry where id = a.parent_entry_id
          ) e on true
          where a.non_control_id is null
             or a.turn_id is null
             or a.settings_id is null
             or (a.needed_ref is not null and a.reference_id is null)
      )
      select a.query_head_id, e.id, e.session_id, e.parent_entry_id, e.kind, e.payload, e.created_at
      from current_anchor a
      join harness_entry e on e.id = a.id
      where a.depth = 0
         or a.id = a.non_control_id
         or a.id = a.turn_id
         or a.id = a.compaction_id
         or a.id = a.settings_id
         or a.id = a.reference_id
      order by a.query_head_id, a.depth asc
      """;

  /**
   * 祖先判定：只比较 id 与 parent，命中 candidate 或到达 ROOT 即停。
   *
   * <p>head 自身也是祖先。外层返回包含计数与祖先命中的聚合行，count=0 时按 head 缺失抛出。
   */
  private static final String LOAD_ANCESTOR =
      """
      with recursive ancestor_path as (
          select id, parent_entry_id
          from harness_entry
          where id = ?
          union all
          select parent.id, parent.parent_entry_id
          from ancestor_path a
          join lateral (
              select id, parent_entry_id, kind
              from harness_entry
              where id = a.parent_entry_id
          ) parent on true
          where a.id is distinct from ?::bigint
            and a.parent_entry_id is not null
      )
      select
          count(id)::int as entry_count,
          coalesce(bool_or(id = ?::bigint), false) as is_ancestor
      from ancestor_path
      """;

  PostgresqlEntryStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  /** 追加前校验候选路径，写入时累加父节点的路径计数，成功后更新事务内路径缓存。 */
  @Override
  public void insert(Entry entry) {
    tx.checkOpen();
    Objects.requireNonNull(entry, "entry");
    if (tx.entries().find(entry.id()).isPresent()) {
      throw new IllegalArgumentException("duplicate entry id " + entry.id());
    }
    if (tx.sessions().find(entry.sessionId()).isEmpty()) {
      throw new IllegalArgumentException("session " + entry.sessionId() + " does not exist");
    }
    if (entry.payload().type().isRoot()) {
      if (hasRoot(entry.sessionId())) {
        throw new IllegalArgumentException(
            "session " + entry.sessionId() + " already has a ROOT entry");
      }
      EntryPath rootPath = new EntryPath(List.of(entry));
      tx.updateJdbc(
          """
          insert into harness_entry (
              id, session_id, parent_entry_id, kind, payload, created_at,
              path_turn_count, path_tool_call_count
          ) values (?, ?, null, 'ROOT', cast(? as jsonb), ?, 0, 0)
          """,
          entry.id(),
          entry.sessionId(),
          PostgresqlHarnessRows.ENTRY_PAYLOADS.encode(entry.payload()),
          PostgresqlHarnessRows.timestamp(entry.createdAt()));
      tx.entryPathCache().put(entry.id(), rootPath);
      return;
    }
    if (!hasRoot(entry.sessionId())) {
      throw new IllegalArgumentException(
          "session " + entry.sessionId() + " must have a ROOT entry before any other entry");
    }
    EntryPath parentPath = tx.entries().loadPath(entry.parentEntryId());
    List<Entry> nextPath = new ArrayList<>(parentPath.entries());
    nextPath.add(entry);
    EntryPath candidatePath = new EntryPath(nextPath);
    if (entry.payload() instanceof IdentityPayload start && start.identity() != null) {
      TurnAuthorizationStore.persist(
          tx,
          List.of(
              new TurnAuthorizationStore.Source(
                  entry.sessionId(), start.ownerThreadId(), start.identity())));
    }
    EntryPathMetrics increment = EntryPathMetrics.increment(entry);
    int inserted =
        tx.updateJdbc(
            """
            insert into harness_entry (
                id, session_id, parent_entry_id, kind, payload, created_at,
                path_turn_count, path_tool_call_count
            )
            select ?, parent.session_id, parent.id, ?, cast(? as jsonb), ?,
                   parent.path_turn_count + ?, parent.path_tool_call_count + ?
            from harness_entry parent
            where parent.session_id = ? and parent.id = ?
            """,
            entry.id(),
            entry.payload().type().name(),
            PostgresqlHarnessRows.ENTRY_PAYLOADS.encode(entry.payload()),
            PostgresqlHarnessRows.timestamp(entry.createdAt()),
            increment.turnCount(),
            increment.toolCallCount(),
            entry.sessionId(),
            entry.parentEntryId());
    if (inserted == 0) {
      throw new IllegalArgumentException("entry " + entry.parentEntryId() + " does not exist");
    }
    tx.entryPathCache().put(entry.id(), candidatePath);
    if (tx.checkpointHook() != null) {
      tx.checkpointHook().afterEntryInserted(tx, entry);
    }
  }

  @Override
  public void insertForkEntries(Long rootEntryId, List<Entry> entries) {
    tx.checkOpen();
    List<Entry> candidate = new ArrayList<>(entries.size() + 1);
    candidate.add(loadPath(rootEntryId).head());
    candidate.addAll(entries);
    EntryPath path = new EntryPath(candidate);
    List<TurnAuthorizationStore.Source> forkSources = new ArrayList<>();
    for (Entry entry : entries) {
      if (entry.payload() instanceof IdentityPayload start && start.identity() != null) {
        forkSources.add(
            new TurnAuthorizationStore.Source(
                entry.sessionId(), start.ownerThreadId(), start.identity()));
      }
    }
    TurnAuthorizationStore.persist(tx, forkSources);
    int turns = 0;
    int tools = 0;
    List<Object[]> batch = new ArrayList<>(FORK_BATCH_SIZE);
    for (int i = 1; i < path.entries().size(); i++) {
      Entry entry = path.entries().get(i);
      EntryPathMetrics increment = EntryPathMetrics.increment(entry);
      turns += increment.turnCount();
      tools += increment.toolCallCount();
      batch.add(
          new Object[] {
            entry.id(),
            entry.sessionId(),
            entry.parentEntryId(),
            entry.payload().type().name(),
            PostgresqlHarnessRows.ENTRY_PAYLOADS.encode(entry.payload()),
            PostgresqlHarnessRows.timestamp(entry.createdAt()),
            turns,
            tools
          });
      if (batch.size() == FORK_BATCH_SIZE || i == path.entries().size() - 1) {
        tx.batchUpdateJdbc(
            """
            insert into harness_entry (
                id, session_id, parent_entry_id, kind, payload, created_at,
                path_turn_count, path_tool_call_count
            ) values (?, ?, ?, ?, cast(? as jsonb), ?, ?, ?)
            """,
            batch);
        batch.clear();
      }
    }
    tx.entryPathCache().put(path.head().id(), path);
  }

  @Override
  public Optional<Entry> find(Long id) {
    tx.checkOpen();
    return TurnAuthorizationStore.queryEntry(tx, "select * from harness_entry where id = ?", id);
  }

  /**
   * 查找指定 Session 的 ROOT Entry。
   *
   * <p>优先复用事务局部 EntryPath 缓存中已有的同 Session 路径根节点；未命中时通过 {@code uk_harness_entry_single_root}
   * 索引点查，并将单节点根路径写回缓存。
   */
  @Override
  public Optional<Entry> findRoot(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    for (EntryPath path : tx.entryPathCache().values()) {
      if (path.root().sessionId().equals(sessionId)) {
        return Optional.of(path.root());
      }
    }
    Optional<Entry> found =
        TurnAuthorizationStore.queryEntry(
            tx,
            """
            select *
            from harness_entry
            where session_id = ? and kind = 'ROOT'
            """,
            sessionId);
    found.ifPresent(
        root -> tx.entryPathCache().putIfAbsent(root.id(), new EntryPath(List.of(root))));
    return found;
  }

  /**
   * 读取指定 head 的完整不可变 EntryPath。
   *
   * <p>优先从事务局部缓存读取；未命中时执行单次递归回溯 CTE（{@link #LOAD_ENTRY_PATH}）并存入缓存。
   */
  @Override
  public EntryPath loadPath(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    EntryPath cached = tx.entryPathCache().get(headEntryId);
    if (cached != null) {
      return cached;
    }
    List<Entry> entries = TurnAuthorizationStore.queryEntries(tx, LOAD_ENTRY_PATH, headEntryId);
    if (entries.isEmpty()) {
      throw new IllegalArgumentException("entry " + headEntryId + " does not exist");
    }
    Set<Long> visited = new HashSet<>();
    for (Entry entry : entries) {
      if (!visited.add(entry.id())) {
        throw new IllegalArgumentException("entry parent cycle detected at " + entry.id());
      }
    }
    EntryPath path = new EntryPath(entries);
    tx.entryPathCache().put(headEntryId, path);
    return path;
  }

  /**
   * 读取分类所需的当前状态。
   *
   * <p>完整路径已缓存时直接派生。冷缓存先递归定位必要锚点，再按 id 点读这些 Entry 的 payload；不调用 {@link
   * #loadPath(Long)}，也不把窄结果写入完整路径缓存。
   */
  @Override
  public EntryCurrentState loadCurrent(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    EntryPath cached = tx.entryPathCache().get(headEntryId);
    if (cached != null) {
      return EntryCurrentState.from(cached);
    }
    return loadCurrentBatch(List.of(headEntryId)).get(headEntryId);
  }

  @Override
  public Map<Long, EntryCurrentState> loadCurrentBatch(Collection<Long> headEntryIds) {
    tx.checkOpen();
    List<Long> heads = headEntryIds.stream().distinct().toList();
    if (heads.isEmpty()) {
      return Map.of();
    }
    String values = String.join(", ", Collections.nCopies(heads.size(), "(cast(? as bigint))"));
    Map<Long, List<Entry>> grouped =
        TurnAuthorizationStore.queryEntriesByHead(
            tx, LOAD_CURRENT_BATCH.formatted(values), heads.toArray());
    Map<Long, EntryCurrentState> result = new LinkedHashMap<>();
    for (Long head : heads) {
      List<Entry> rows = grouped.get(head);
      if (rows == null) {
        throw new IllegalArgumentException("entry " + head + " does not exist");
      }
      result.put(head, toCurrentState(rows));
    }
    return result;
  }

  private static EntryCurrentState toCurrentState(List<Entry> rows) {
    Entry nonControl = firstMatching(rows, entry -> !entry.payload().type().isControl());
    Entry turnAnchor =
        firstMatching(
            rows,
            entry ->
                entry.payload() instanceof TurnStartPayload
                    || entry.payload() instanceof TurnEndPayload);
    Entry settingsAnchor = firstMatching(rows, entry -> settingsOf(entry) != null);
    Entry referenced = referencedTurnStart(rows, nonControl);
    Entry open =
        turnAnchor != null && turnAnchor.payload() instanceof TurnStartPayload ? turnAnchor : null;
    Entry compactionAnchor =
        firstMatching(
            rows,
            entry ->
                entry.payload() instanceof CompactionStartPayload
                    || entry.payload() instanceof CompactionEndPayload);
    Entry openCompaction =
        compactionAnchor != null && compactionAnchor.payload() instanceof CompactionStartPayload
            ? compactionAnchor
            : null;
    return new EntryCurrentState(
        head(rows),
        nonControl,
        open,
        referenced,
        openCompaction,
        referencedCompactionStart(rows, nonControl),
        settingsOf(settingsAnchor));
  }

  /** 非控制锚点为闭合该 Turn 的 TURN_END 时，它引用的 TURN_START 也是分类输入：只在同批锚点行中查找，绝不额外查询。 */
  private static Entry referencedTurnStart(List<Entry> rows, Entry nonControl) {
    if (!(nonControl != null && nonControl.payload() instanceof TurnEndPayload end)) {
      return null;
    }
    Long turnStartEntryId = end.turnStartEntryId();
    return firstMatching(
        rows,
        entry ->
            entry.id().equals(turnStartEntryId) && entry.payload() instanceof TurnStartPayload);
  }

  private static Entry referencedCompactionStart(List<Entry> rows, Entry nonControl) {
    if (!(nonControl != null && nonControl.payload() instanceof CompactionEndPayload end)) {
      return null;
    }
    return firstMatching(rows, entry -> entry.id().equals(end.compactionStartEntryId()));
  }

  private static Entry head(List<Entry> rows) {
    return rows.get(0);
  }

  private static Entry firstMatching(List<Entry> rows, Predicate<Entry> condition) {
    for (Entry entry : rows) {
      if (condition.test(entry)) {
        return entry;
      }
    }
    return null;
  }

  /** 按 head 主键读取追加时累积的路径计数。 */
  @Override
  public EntryPathMetrics loadPathMetrics(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    return tx.queryOne(
            "select path_turn_count, path_tool_call_count from harness_entry where id = ?",
            (row, index) ->
                new EntryPathMetrics(
                    row.getInt("path_turn_count"), row.getInt("path_tool_call_count")),
            headEntryId)
        .orElseThrow(
            () -> new IllegalArgumentException("entry " + headEntryId + " does not exist"));
  }

  /**
   * 判断 candidate 是否位于 head 的祖先链上，含 head 自身。
   *
   * <p>完整路径已缓存时直接比较。冷查询命中目标即停；未知或其它分支返回 false，head 缺失沿完整路径读取拒绝。
   */
  @Override
  public boolean isAncestor(Long headEntryId, Long candidateEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    Objects.requireNonNull(candidateEntryId, "candidateEntryId");
    EntryPath cached = tx.entryPathCache().get(headEntryId);
    if (cached != null) {
      for (Entry entry : cached.entries()) {
        if (entry.id().equals(candidateEntryId)) {
          return true;
        }
      }
      return false;
    }
    AncestorRow row =
        tx.queryOne(
                LOAD_ANCESTOR,
                PostgresqlEntryStore::ancestorRow,
                headEntryId,
                candidateEntryId,
                candidateEntryId)
            .orElseThrow();
    if (row.entryCount() == 0) {
      throw new IllegalArgumentException("entry " + headEntryId + " does not exist");
    }
    return row.isAncestor();
  }

  /**
   * 读取 head 相对游标的增量链。
   *
   * <p>完整路径已在本事务缓存中时直接截取，不查询。冷缓存只执行一条在游标处停止的递归 CTE，不先 {@link #loadPath(Long)}，也不把部分结果写入完整路径缓存。
   */
  @Override
  public EntrySlice loadSlice(Long headEntryId, Long afterEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    EntryPath cached = tx.entryPathCache().get(headEntryId);
    if (cached != null) {
      return slice(cached.entries(), afterEntryId);
    }
    if (afterEntryId == null) {
      return new EntrySlice(null, loadPath(headEntryId).entries());
    }
    List<Entry> rows =
        TurnAuthorizationStore.queryEntries(tx, LOAD_ENTRY_SLICE, headEntryId, afterEntryId);
    if (rows.isEmpty()) {
      throw new IllegalArgumentException("entry " + headEntryId + " does not exist");
    }
    boolean ancestor = rows.get(0).id().equals(afterEntryId);
    List<Entry> entries = ancestor ? rows.subList(1, rows.size()) : rows;
    return new EntrySlice(ancestor ? afterEntryId : null, entries);
  }

  private static EntrySlice slice(List<Entry> rootToHead, Long afterEntryId) {
    if (afterEntryId == null) {
      return new EntrySlice(null, rootToHead);
    }
    for (int i = 0; i < rootToHead.size(); i++) {
      if (rootToHead.get(i).id().equals(afterEntryId)) {
        return new EntrySlice(afterEntryId, rootToHead.subList(i + 1, rootToHead.size()));
      }
    }
    return new EntrySlice(null, rootToHead);
  }

  /**
   * 读取指定 head 所在 branch 的生效 settings（等价于 {@link EntryPath#baseSettings()}）。
   *
   * <p>若完整路径已在事务局部缓存中命中，直接在内存中派生；cold cache 则执行窄查询 CTE（{@link #LOAD_BRANCH_SETTINGS}），只返回 ROOT 与非
   * COMPACTION TURN_START 节点，绝不物化完整 EntryPath、也绝不把部分投影写入完整路径缓存。
   */
  @Override
  public BranchSettings loadBranchSettings(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    EntryPath cached = tx.entryPathCache().get(headEntryId);
    if (cached != null) {
      return cached.baseSettings();
    }
    List<Entry> rows = TurnAuthorizationStore.queryEntries(tx, LOAD_BRANCH_SETTINGS, headEntryId);
    if (rows.isEmpty()) {
      throw new IllegalArgumentException("entry " + headEntryId + " does not exist");
    }
    // 结果按 ROOT 到 head 排列：从 head 端回看，首个 settings 载体就是离 head 最近的生效快照。
    for (int i = rows.size() - 1; i >= 0; i--) {
      EntryPayload payload = rows.get(i).payload();
      if (payload instanceof TurnStartPayload start) {
        return start.settings();
      } else if (payload instanceof NativeLaunchPayload launch) {
        return launch.settings();
      } else if (payload instanceof SettingsPayload applied) {
        return applied.settings();
      } else if (payload instanceof RootPayload root) {
        return root.settings();
      }
    }
    throw new IllegalArgumentException("entry path for " + headEntryId + " carries no settings");
  }

  @Override
  public List<Entry> loadPageBySession(Long sessionId, Long afterEntryId, int limit) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
    if (tx.sessions().find(sessionId).isEmpty()) {
      throw new IllegalArgumentException("session " + sessionId + " does not exist");
    }
    if (afterEntryId == null) {
      return TurnAuthorizationStore.queryEntries(
          tx,
          """
          select *
          from harness_entry
          where session_id = ?
          order by sequence
          limit ?
          """,
          sessionId,
          limit);
    }
    long afterSequence =
        tx.queryOne(
                """
                select sequence
                from harness_entry
                where session_id = ? and id = ?
                """,
                (resultSet, rowNumber) -> resultSet.getLong(1),
                sessionId,
                afterEntryId)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "cursor entry "
                            + afterEntryId
                            + " does not belong to session "
                            + sessionId));
    return TurnAuthorizationStore.queryEntries(
        tx,
        """
        select *
        from harness_entry
        where session_id = ? and sequence > ?
        order by sequence
        limit ?
        """,
        sessionId,
        afterSequence,
        limit);
  }

  @Override
  public Optional<Entry> findToolResultByInvocationId(Long sessionId, Long invocationId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(invocationId, "invocationId");
    return TurnAuthorizationStore.queryEntry(
        tx,
        """
        select *
        from harness_entry
        where session_id = ?
          and kind = 'MESSAGE'
          and payload -> 'toolResultMetadata' ->> 'invocationId' = ?
        """,
        sessionId,
        invocationId.toString());
  }

  @Override
  public void pruneBranchHistory(Long sessionId, List<Long> deletedThreadIds) {
    tx.checkOpen();
    tx.entryPathCache().values().removeIf(path -> path.root().sessionId().equals(sessionId));
    tx.updateJdbc(
        """
        with recursive kept(id) as (
          select head_entry_id from harness_thread where session_id = ?
          union
          select e.parent_entry_id from harness_entry e join kept k on k.id = e.id
          where e.parent_entry_id is not null
        )
        delete from harness_entry e where e.session_id = ?
          and not exists (select 1 from kept where kept.id = e.id)
        """,
        sessionId,
        sessionId);
    // 控制快照随原 Thread 级联删除。共享历史仍保留原作者和内容，但不再是执行锚点。
    tx.updateJdbc(
        """
        update harness_entry set payload = payload - 'identity'
        where session_id = ? and kind in ('TURN_START','COMPACTION_START','NATIVE_LAUNCH','NATIVE_TERMINAL')
          and payload ->> 'identity' is not null
          and (payload ->> 'ownerThreadId')::bigint = any(cast(? as bigint[]))
        """,
        sessionId,
        "{" + String.join(",", deletedThreadIds.stream().map(String::valueOf).toList()) + "}");
  }

  /** 删除指定 Session 下的全部 Entry 节点，并同步驱逐事务内缓存。 */
  @Override
  public int delete(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    tx.entryPathCache().values().removeIf(path -> path.root().sessionId().equals(sessionId));
    return tx.updateJdbc("delete from harness_entry where session_id = ?", sessionId);
  }

  private static BranchSettings settingsOf(Entry entry) {
    if (entry.payload() instanceof TurnStartPayload start) {
      return start.settings();
    }
    if (entry.payload() instanceof NativeLaunchPayload launch) {
      return launch.settings();
    }
    if (entry.payload() instanceof SettingsPayload applied) {
      return applied.settings();
    }
    if (entry.payload() instanceof RootPayload root) {
      return root.settings();
    }
    return null;
  }

  private static AncestorRow ancestorRow(ResultSet resultSet, int rowNumber) throws SQLException {
    return new AncestorRow(resultSet.getInt("entry_count"), resultSet.getBoolean("is_ancestor"));
  }

  private record AncestorRow(int entryCount, boolean isAncestor) {}

  private boolean hasRoot(Long sessionId) {
    Boolean exists =
        tx.queryForObject(
            """
            select exists (
                select 1
                from harness_entry
                where session_id = ? and kind = 'ROOT'
            )
            """,
            Boolean.class,
            sessionId);
    return Boolean.TRUE.equals(exists);
  }
}
