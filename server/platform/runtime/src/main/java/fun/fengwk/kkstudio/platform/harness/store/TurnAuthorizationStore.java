package fun.fengwk.kkstudio.platform.harness.store;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code harness_control_authorization} 与 payload 内 {@code identity} 引用的同事务读写边界。
 *
 * <p>控制授权范围限定在同一 {@code session_id} 与同一执行根 {@code root_thread_id} 内：锚定原 Thread 由 {@code
 * (session_id, thread_id)} 外键证明；同根压缩子 Thread 可复用父控制授权，跨 Session 或跨执行根借用一律拒绝。
 * 写路径先落快照再写引用，读路径按批一次查快照与来源 Thread 并逐项核对来源。仅对携带 identity 的 payload 类型解析一次 JSON。
 */
final class TurnAuthorizationStore {
  private static final List<String> COLUMN_NAMES =
      List.of(
          "control_id",
          "actor_id",
          "space_id",
          "agent_id",
          "agent_owner_id",
          "driver_id",
          "environment_id",
          "environment_owner_id",
          "cwd",
          "delegation_path",
          "authorization_epoch");

  private static final Set<String> IDENTITY_ENTRY_KINDS =
      Set.of("TURN_START", "COMPACTION_START", "NATIVE_LAUNCH", "NATIVE_TERMINAL");

  private static final String INSERT_SQL =
      """
      insert into harness_control_authorization (
          control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
          environment_id, environment_owner_id, cwd, delegation_path, authorization_epoch
      ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as bigint[]), ?)
      on conflict (control_id) do nothing
      """;

  private static final String SCOPED_SELECT =
      """
      select %s, a.session_id as anchor_session_id, a.thread_id as anchor_thread_id, a.history_thread_id,
             anchor.root_thread_id as anchor_root_thread_id
      from harness_control_authorization a
      left join harness_thread anchor on anchor.session_id = a.session_id and anchor.id = a.thread_id
      where a.control_id = any(cast(? as bigint[]))
      """;

  static final RowMapper<TurnIdentity> ROW = (resultSet, rowNumber) -> mapRow(resultSet, "");

  private static final RowMapper<RawEntry> RAW_ENTRY =
      (rs, rowNumber) ->
          new RawEntry(
              rs.getObject("id", Long.class),
              rs.getObject("session_id", Long.class),
              rs.getObject("parent_entry_id", Long.class),
              rs.getString("kind"),
              rs.getString("payload"),
              rs.getTimestamp("created_at").toInstant());

  private static final RowMapper<RawCommand> RAW_COMMAND =
      (rs, rowNumber) ->
          new RawCommand(
              rs.getObject("thread_id", Long.class),
              rs.getLong("sequence"),
              rs.getString("kind"),
              rs.getString("payload"),
              CommandKeyKind.valueOf(rs.getString("key_kind")),
              rs.getObject("idempotency_key", UUID.class),
              rs.getString("request_hash"),
              rs.getObject("applied_entry_id", Long.class),
              rs.getObject("stop_request_id", UUID.class),
              rs.getTimestamp("cancelled_at") == null
                  ? null
                  : rs.getTimestamp("cancelled_at").toInstant(),
              rs.getTimestamp("created_at").toInstant(),
              rs.getObject("submitted_by_user_id", Long.class));

  private TurnAuthorizationStore() {}

  record Source(Long sessionId, Long threadId, TurnIdentity identity) {}

  private record Ref(@Nullable Long sessionId, Long threadId, Long controlId) {}

  private record ThreadScope(
      Long threadId, Long sessionId, Long rootThreadId, @Nullable Long compactionParentId) {}

  private record ScopedSnapshot(
      TurnIdentity identity,
      Long sessionId,
      @Nullable Long rootThreadId,
      @Nullable Long anchorThreadId,
      @Nullable Long historyThreadId) {}

  static String selectColumns(String alias, String prefix) {
    String qualifier = alias.isEmpty() ? "" : alias + ".";
    return COLUMN_NAMES.stream()
        .map(column -> qualifier + column + " as " + prefix + column)
        .collect(Collectors.joining(", "));
  }

  static TurnIdentity mapRow(ResultSet rs, String prefix) throws SQLException {
    Long environmentId = rs.getObject(prefix + "environment_id", Long.class);
    TurnIdentity.Placement placement =
        environmentId == null
            ? null
            : new TurnIdentity.Placement(
                environmentId,
                rs.getObject(prefix + "environment_owner_id", Long.class),
                rs.getString(prefix + "cwd"));
    Object[] path = (Object[]) rs.getArray(prefix + "delegation_path").getArray();
    List<Long> delegationPath = Arrays.stream(path).map(value -> (Long) value).toList();
    return new TurnIdentity(
        rs.getObject(prefix + "control_id", Long.class),
        rs.getObject(prefix + "actor_id", Long.class),
        rs.getObject(prefix + "space_id", Long.class),
        new TurnIdentity.AgentRef(
            rs.getObject(prefix + "agent_id", Long.class),
            rs.getObject(prefix + "agent_owner_id", Long.class),
            rs.getString(prefix + "driver_id")),
        placement,
        delegationPath,
        rs.getLong(prefix + "authorization_epoch"));
  }

  static @Nullable TurnIdentity identityOf(ThreadCommandPayload payload) {
    if (payload instanceof UserMessageCommandPayload message) {
      return message.identity();
    }
    if (payload instanceof CustomMessageCommandPayload message) {
      return message.identity();
    }
    return null;
  }

  /** 在本事务内一次持久化控制授权；已存在控制目标必须与冻结事实及同 Session/同根范围一致。 */
  static void persist(PostgresqlHarnessTransaction tx, Collection<Source> sources) {
    Map<Long, Source> firstByControl = new LinkedHashMap<>();
    for (Source source : sources) {
      Source previous = firstByControl.putIfAbsent(source.identity().controlId(), source);
      if (previous != null && !previous.identity().equals(source.identity())) {
        throw new IllegalArgumentException(
            "conflicting control authorization snapshots for " + source.identity().controlId());
      }
    }
    if (firstByControl.isEmpty()) {
      return;
    }
    List<Object[]> batch =
        firstByControl.values().stream()
            .map(
                source -> {
                  TurnIdentity identity = source.identity();
                  return new Object[] {
                    identity.controlId(),
                    source.sessionId(),
                    source.threadId(),
                    identity.actorId(),
                    identity.spaceId(),
                    identity.agent().agentId(),
                    identity.agent().ownerId(),
                    identity.agent().driverId(),
                    identity.placement() == null ? null : identity.placement().environmentId(),
                    identity.placement() == null ? null : identity.placement().environmentOwnerId(),
                    identity.placement() == null ? null : identity.placement().cwd(),
                    arrayLiteral(identity.delegationPath()),
                    identity.authorizationEpoch()
                  };
                })
            .toList();
    tx.batchUpdateJdbc(INSERT_SQL, batch);

    Map<Long, ScopedSnapshot> stored = loadSnapshots(tx, firstByControl.keySet());
    for (Map.Entry<Long, Source> entry : firstByControl.entrySet()) {
      ScopedSnapshot snapshot = stored.get(entry.getKey());
      if (snapshot == null) {
        throw new IllegalStateException(
            "control authorization snapshot was not persisted: " + entry.getKey());
      }
      if (!snapshot.identity().equals(entry.getValue().identity())) {
        throw new IllegalArgumentException(
            "immutable control authorization snapshot differs for " + entry.getKey());
      }
    }
    List<Ref> refs =
        sources.stream()
            .map(
                source ->
                    new Ref(source.sessionId(), source.threadId(), source.identity().controlId()))
            .toList();
    requireInScope(tx, refs, stored, false);
  }

  static List<Entry> queryEntries(
      PostgresqlHarnessTransaction tx, String sql, Object... arguments) {
    return decodeEntries(tx, tx.queryList(sql, RAW_ENTRY, arguments));
  }

  static Map<Long, List<Entry>> queryEntriesByHead(
      PostgresqlHarnessTransaction tx, String sql, Object... arguments) {
    List<Long> heads = new ArrayList<>();
    List<RawEntry> raw =
        tx.queryList(
            sql,
            (rs, row) -> {
              heads.add(rs.getObject("query_head_id", Long.class));
              return RAW_ENTRY.mapRow(rs, row);
            },
            arguments);
    List<Entry> entries = decodeEntries(tx, raw);
    Map<Long, List<Entry>> grouped = new LinkedHashMap<>();
    for (int i = 0; i < entries.size(); i++) {
      grouped.computeIfAbsent(heads.get(i), key -> new ArrayList<>()).add(entries.get(i));
    }
    return grouped;
  }

  private static List<Entry> decodeEntries(PostgresqlHarnessTransaction tx, List<RawEntry> raw) {
    if (raw.isEmpty()) {
      return List.of();
    }
    List<JsonNode> trees = new ArrayList<>(Collections.nCopies(raw.size(), null));
    List<Ref> refs = new ArrayList<>();
    for (int i = 0; i < raw.size(); i++) {
      RawEntry row = raw.get(i);
      if (!IDENTITY_ENTRY_KINDS.contains(row.kind())) {
        continue;
      }
      JsonNode tree = parse(row.payload());
      trees.set(i, tree);
      Long controlId = referenceOf(tree);
      if (controlId != null) {
        Long ownerThreadId = requiredId(tree.get("ownerThreadId"), "ownerThreadId");
        refs.add(new Ref(row.sessionId(), ownerThreadId, controlId));
      }
    }
    Map<Long, ScopedSnapshot> snapshots =
        refs.isEmpty() ? Map.of() : loadSnapshots(tx, refs.stream().map(Ref::controlId).toList());
    if (!refs.isEmpty()) {
      requireInScope(tx, refs, snapshots, true);
    }
    List<Entry> entries = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      RawEntry row = raw.get(i);
      EntryType type = EntryType.valueOf(row.kind());
      var payload =
          trees.get(i) != null
              ? PostgresqlHarnessRows.ENTRY_PAYLOADS.decodeNode(
                  type, trees.get(i), ref -> snapshotOf(snapshots, ref).identity())
              : PostgresqlHarnessRows.ENTRY_PAYLOADS.decode(type, row.payload());
      entries.add(
          new Entry(row.id(), row.sessionId(), row.parentEntryId(), payload, row.createdAt()));
    }
    return List.copyOf(entries);
  }

  static Optional<Entry> queryEntry(
      PostgresqlHarnessTransaction tx, String sql, Object... arguments) {
    List<Entry> entries = queryEntries(tx, sql, arguments);
    if (entries.size() > 1) {
      throw new IllegalStateException(
          "query expected at most one entry but returned " + entries.size());
    }
    return entries.isEmpty() ? Optional.empty() : Optional.of(entries.getFirst());
  }

  static List<ThreadCommand> queryCommands(
      PostgresqlHarnessTransaction tx, String sql, Object... arguments) {
    List<RawCommand> raw = tx.queryList(sql, RAW_COMMAND, arguments);
    if (raw.isEmpty()) {
      return List.of();
    }
    List<JsonNode> trees = new ArrayList<>(Collections.nCopies(raw.size(), null));
    List<Ref> refs = new ArrayList<>();
    for (int i = 0; i < raw.size(); i++) {
      RawCommand row = raw.get(i);
      if (row.payload() == null
          || !(ThreadCommandType.USER_MESSAGE.name().equals(row.kind())
              || ThreadCommandType.CUSTOM_MESSAGE.name().equals(row.kind()))) {
        continue;
      }
      JsonNode tree = parse(row.payload());
      trees.set(i, tree);
      Long controlId = referenceOf(tree);
      if (controlId != null) {
        refs.add(new Ref(null, row.threadId(), controlId));
      }
    }
    Map<Long, ScopedSnapshot> snapshots =
        refs.isEmpty() ? Map.of() : loadSnapshots(tx, refs.stream().map(Ref::controlId).toList());
    if (!refs.isEmpty()) {
      requireInScope(tx, refs, snapshots, true);
    }
    List<ThreadCommand> commands = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      RawCommand row = raw.get(i);
      ThreadCommandType type = ThreadCommandType.valueOf(row.kind());
      ThreadCommandPayload payload =
          trees.get(i) != null
              ? PostgresqlHarnessRows.COMMAND_PAYLOADS.decodeNode(
                  type, trees.get(i), ref -> snapshotOf(snapshots, ref).identity())
              : row.payload() == null
                  ? null
                  : PostgresqlHarnessRows.COMMAND_PAYLOADS.decode(type, row.payload());
      commands.add(
          new ThreadCommand(
              row.threadId(),
              row.sequence(),
              type,
              payload,
              row.idempotencyKey(),
              row.requestHash(),
              row.appliedEntryId(),
              row.stopRequestId(),
              row.cancelledAt(),
              row.createdAt(),
              row.submittedBy(),
              row.keyKind()));
    }
    return List.copyOf(commands);
  }

  static Optional<ThreadCommand> queryCommand(
      PostgresqlHarnessTransaction tx, String sql, Object... arguments) {
    List<ThreadCommand> commands = queryCommands(tx, sql, arguments);
    if (commands.size() > 1) {
      throw new IllegalStateException(
          "query expected at most one command but returned " + commands.size());
    }
    return commands.isEmpty() ? Optional.empty() : Optional.of(commands.getFirst());
  }

  private static void requireInScope(
      PostgresqlHarnessTransaction tx,
      List<Ref> refs,
      Map<Long, ScopedSnapshot> snapshots,
      boolean read) {
    List<Long> threadIds = refs.stream().map(Ref::threadId).distinct().toList();
    Map<Long, ThreadScope> threads = new LinkedHashMap<>();
    tx.queryList(
            """
            select id, session_id, root_thread_id,
                   case when kind = 'COMPACTION' then parent_thread_id end as compaction_parent_id
            from harness_thread where id = any(cast(? as bigint[]))
            """,
            (rs, row) ->
                new ThreadScope(
                    rs.getObject("id", Long.class),
                    rs.getObject("session_id", Long.class),
                    rs.getObject("root_thread_id", Long.class),
                    rs.getObject("compaction_parent_id", Long.class)),
            arrayLiteral(threadIds))
        .forEach(scope -> threads.put(scope.threadId(), scope));
    for (Ref ref : refs) {
      ScopedSnapshot snapshot = snapshotOf(snapshots, ref.controlId());
      ThreadScope thread = threads.get(ref.threadId());
      boolean mismatch;
      if (snapshot.historyThreadId() != null) {
        // 归档后只允许读取同一 Session 已删除作者的历史；不能用于 Command、执行或新写入。
        mismatch =
            !read
                || thread != null
                || !snapshot.sessionId().equals(ref.sessionId())
                || !snapshot.historyThreadId().equals(ref.threadId());
      } else if (thread == null) {
        // Pre-insert Entry may precede its Thread row in the same transaction; the deferred FK
        // guarantees the exact anchor thread at commit, so only the anchor thread itself qualifies.
        mismatch =
            read
                || !ref.threadId().equals(snapshot.anchorThreadId())
                || ref.sessionId() == null
                || !snapshot.sessionId().equals(ref.sessionId());
      } else {
        mismatch =
            (ref.sessionId() != null && !ref.sessionId().equals(thread.sessionId()))
                || !snapshot.sessionId().equals(thread.sessionId())
                || !thread.rootThreadId().equals(snapshot.rootThreadId())
                || (!snapshot.anchorThreadId().equals(thread.threadId())
                    && !snapshot.anchorThreadId().equals(thread.compactionParentId()));
      }
      if (mismatch) {
        String message =
            "control authorization reference crosses session or execution root: control="
                + ref.controlId()
                + " thread="
                + ref.threadId();
        if (read) {
          throw new IllegalStateException(message);
        }
        throw new IllegalArgumentException(message);
      }
    }
  }

  private static Map<Long, ScopedSnapshot> loadSnapshots(
      PostgresqlHarnessTransaction tx, Collection<Long> controlIds) {
    if (controlIds.isEmpty()) {
      return Map.of();
    }
    List<ScopedSnapshot> rows =
        tx.queryList(
            SCOPED_SELECT.formatted(selectColumns("a", "")),
            (rs, row) ->
                new ScopedSnapshot(
                    mapRow(rs, ""),
                    rs.getObject("anchor_session_id", Long.class),
                    rs.getObject("anchor_root_thread_id", Long.class),
                    rs.getObject("anchor_thread_id", Long.class),
                    rs.getObject("history_thread_id", Long.class)),
            arrayLiteral(controlIds));
    Map<Long, ScopedSnapshot> byId = new LinkedHashMap<>();
    for (ScopedSnapshot row : rows) {
      byId.put(row.identity().controlId(), row);
    }
    return Map.copyOf(byId);
  }

  private static ScopedSnapshot snapshotOf(Map<Long, ScopedSnapshot> snapshots, Long controlId) {
    ScopedSnapshot snapshot = snapshots.get(controlId);
    if (snapshot == null) {
      throw new IllegalStateException("missing control authorization snapshot " + controlId);
    }
    return snapshot;
  }

  private static JsonNode parse(String json) {
    JsonNode tree = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, json);
    if (tree == null || tree.isMissingNode()) {
      throw new IllegalArgumentException("malformed payload JSON");
    }
    return tree;
  }

  private static @Nullable Long referenceOf(JsonNode tree) {
    JsonNode identity = tree.get("identity");
    if (identity == null || identity.isNull()) {
      return null;
    }
    return requiredId(identity, "identity");
  }

  private static Long requiredId(JsonNode node, String field) {
    if (node == null || !node.isString()) {
      throw new IllegalArgumentException(
          field + " must be a canonical positive decimal reference string");
    }
    return DecimalLongs.parsePositive(node.stringValue(), field);
  }

  private static String arrayLiteral(Collection<Long> ids) {
    return ids.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
  }

  private record RawEntry(
      Long id,
      Long sessionId,
      Long parentEntryId,
      String kind,
      String payload,
      Instant createdAt) {}

  private record RawCommand(
      Long threadId,
      long sequence,
      String kind,
      @Nullable String payload,
      CommandKeyKind keyKind,
      UUID idempotencyKey,
      String requestHash,
      @Nullable Long appliedEntryId,
      @Nullable UUID stopRequestId,
      @Nullable Instant cancelledAt,
      Instant createdAt,
      @Nullable Long submittedBy) {}
}
