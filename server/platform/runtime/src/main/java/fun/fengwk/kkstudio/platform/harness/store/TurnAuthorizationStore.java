package fun.fengwk.kkstudio.platform.harness.store;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryType;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code harness_turn_authorization} 与 payload 内 {@code identity} 引用的同事务读写边界。
 *
 * <p>写路径先把完整授权事实落表（同一控制目标重复引用必须完全一致，绝不覆盖），再写入只含 UUID 引用字符串的 JSON； 读路径按一批行收集引用一次查表，批量恢复内存 {@link
 * TurnIdentity}。授权快照缺失时拒绝读取，绝不静默丢弃身份。
 */
final class TurnAuthorizationStore {
  private static final List<String> COLUMN_NAMES =
      List.of(
          "turn_id",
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

  private static final String INSERT_SQL =
      """
      insert into harness_turn_authorization (
          turn_id, session_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
          environment_id, environment_owner_id, cwd, delegation_path, authorization_epoch
      ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as uuid[]), ?)
      on conflict (turn_id) do nothing
      """;

  static final RowMapper<TurnIdentity> ROW = (resultSet, rowNumber) -> mapRow(resultSet, "");

  private static final RowMapper<RawEntry> RAW_ENTRY =
      (rs, rowNumber) ->
          new RawEntry(
              rs.getObject("id", UUID.class),
              rs.getObject("session_id", UUID.class),
              rs.getObject("parent_entry_id", UUID.class),
              rs.getString("kind"),
              rs.getString("payload"),
              rs.getTimestamp("created_at").toInstant());

  private static final RowMapper<RawCommand> RAW_COMMAND =
      (rs, rowNumber) ->
          new RawCommand(
              rs.getObject("thread_id", UUID.class),
              rs.getLong("sequence"),
              rs.getString("kind"),
              rs.getString("payload"),
              rs.getObject("idempotency_key", UUID.class),
              rs.getString("request_hash"),
              rs.getObject("applied_entry_id", UUID.class),
              rs.getObject("stop_request_id", UUID.class),
              rs.getTimestamp("cancelled_at") == null
                  ? null
                  : rs.getTimestamp("cancelled_at").toInstant(),
              rs.getTimestamp("created_at").toInstant(),
              rs.getObject("submitted_by_user_id", UUID.class));

  private TurnAuthorizationStore() {}

  static String selectColumns(String alias, String prefix) {
    String qualifier = alias.isEmpty() ? "" : alias + ".";
    return COLUMN_NAMES.stream()
        .map(column -> qualifier + column + " as " + prefix + column)
        .collect(Collectors.joining(", "));
  }

  static TurnIdentity mapRow(ResultSet rs, String prefix) throws SQLException {
    UUID environmentId = rs.getObject(prefix + "environment_id", UUID.class);
    TurnIdentity.Placement placement =
        environmentId == null
            ? null
            : new TurnIdentity.Placement(
                environmentId,
                rs.getObject(prefix + "environment_owner_id", UUID.class),
                rs.getString(prefix + "cwd"));
    Object[] path = (Object[]) rs.getArray(prefix + "delegation_path").getArray();
    List<UUID> delegationPath = Arrays.stream(path).map(value -> (UUID) value).toList();
    return new TurnIdentity(
        rs.getObject(prefix + "turn_id", UUID.class),
        rs.getObject(prefix + "actor_id", UUID.class),
        rs.getObject(prefix + "space_id", UUID.class),
        new TurnIdentity.AgentRef(
            rs.getObject(prefix + "agent_id", UUID.class),
            rs.getObject(prefix + "agent_owner_id", UUID.class),
            rs.getString(prefix + "driver_id")),
        placement,
        delegationPath,
        rs.getLong(prefix + "authorization_epoch"));
  }

  static @Nullable TurnIdentity identityOf(EntryPayload payload) {
    return payload instanceof TurnStartPayload start ? start.identity() : null;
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

  /** 在本事务内一次持久化去重后的授权快照；已存在控制目标必须与冻结事实逐项一致。 */
  static void persist(
      PostgresqlHarnessTransaction tx, UUID sessionId, Collection<TurnIdentity> identities) {
    Map<UUID, TurnIdentity> unique = new LinkedHashMap<>();
    for (TurnIdentity identity : identities) {
      if (identity == null) {
        continue;
      }
      TurnIdentity previous = unique.putIfAbsent(identity.turnId(), identity);
      if (previous != null && !previous.equals(identity)) {
        throw new IllegalArgumentException(
            "conflicting turn authorization snapshots for " + identity.turnId());
      }
    }
    if (unique.isEmpty()) {
      return;
    }
    List<Object[]> batch =
        unique.values().stream()
            .map(
                identity ->
                    new Object[] {
                      identity.turnId(),
                      sessionId,
                      identity.actorId(),
                      identity.spaceId(),
                      identity.agent().agentId(),
                      identity.agent().ownerId(),
                      identity.agent().driverId(),
                      identity.placement() == null ? null : identity.placement().environmentId(),
                      identity.placement() == null
                          ? null
                          : identity.placement().environmentOwnerId(),
                      identity.placement() == null ? null : identity.placement().cwd(),
                      arrayLiteral(identity.delegationPath()),
                      identity.authorizationEpoch()
                    })
            .toList();
    tx.batchUpdateJdbc(INSERT_SQL, batch);
    Map<UUID, TurnIdentity> stored = find(tx, unique.keySet());
    for (TurnIdentity identity : unique.values()) {
      TurnIdentity row = stored.get(identity.turnId());
      if (row == null) {
        throw new IllegalStateException(
            "turn authorization snapshot was not persisted: " + identity.turnId());
      }
      requireSameSnapshot(row, identity);
    }
  }

  static Map<UUID, TurnIdentity> find(PostgresqlHarnessTransaction tx, Collection<UUID> turnIds) {
    if (turnIds.isEmpty()) {
      return Map.of();
    }
    List<TurnIdentity> rows =
        tx.queryList(
            "select "
                + selectColumns("", "")
                + " from harness_turn_authorization where turn_id = any(cast(? as uuid[]))",
            ROW,
            arrayLiteral(turnIds));
    Map<UUID, TurnIdentity> byId = new LinkedHashMap<>();
    for (TurnIdentity row : rows) {
      byId.put(row.turnId(), row);
    }
    return Map.copyOf(byId);
  }

  static TurnIdentity require(PostgresqlHarnessTransaction tx, UUID turnId) {
    TurnIdentity identity = find(tx, List.of(turnId)).get(turnId);
    if (identity == null) {
      throw new IllegalStateException("missing turn authorization snapshot " + turnId);
    }
    return identity;
  }

  static List<Entry> queryEntries(
      PostgresqlHarnessTransaction tx, String sql, Object... arguments) {
    List<RawEntry> raw = tx.queryList(sql, RAW_ENTRY, arguments);
    if (raw.isEmpty()) {
      return List.of();
    }
    Map<UUID, TurnIdentity> snapshots =
        loadSnapshots(tx, raw.stream().map(RawEntry::payload).toList());
    List<Entry> entries = new ArrayList<>(raw.size());
    for (RawEntry row : raw) {
      entries.add(
          new Entry(
              row.id(),
              row.sessionId(),
              row.parentEntryId(),
              PostgresqlHarnessRows.ENTRY_PAYLOADS.decode(
                  EntryType.valueOf(row.kind()),
                  row.payload(),
                  ref -> requireSnapshot(snapshots, ref)),
              row.createdAt()));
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
    List<String> payloads =
        raw.stream().map(RawCommand::payload).filter(payload -> payload != null).toList();
    Map<UUID, TurnIdentity> snapshots = loadSnapshots(tx, payloads);
    List<ThreadCommand> commands = new ArrayList<>(raw.size());
    for (RawCommand row : raw) {
      ThreadCommandType type = ThreadCommandType.valueOf(row.kind());
      ThreadCommandPayload payload =
          row.payload() == null
              ? null
              : PostgresqlHarnessRows.COMMAND_PAYLOADS.decode(
                  type, row.payload(), ref -> requireSnapshot(snapshots, ref));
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
              row.submittedBy()));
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

  private static Map<UUID, TurnIdentity> loadSnapshots(
      PostgresqlHarnessTransaction tx, List<String> payloads) {
    List<UUID> references = new ArrayList<>();
    for (String payload : payloads) {
      JsonNode root = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, payload);
      JsonNode identity = root.get("identity");
      if (identity != null) {
        if (!identity.isString()) {
          throw new IllegalArgumentException("identity must be a canonical UUID reference string");
        }
        references.add(Uuids.parseCanonical(identity.stringValue(), "identity"));
      }
    }
    return find(tx, references);
  }

  private static TurnIdentity requireSnapshot(Map<UUID, TurnIdentity> snapshots, UUID reference) {
    TurnIdentity identity = snapshots.get(reference);
    if (identity == null) {
      throw new IllegalStateException("missing turn authorization snapshot " + reference);
    }
    return identity;
  }

  private static void requireSameSnapshot(TurnIdentity stored, TurnIdentity expected) {
    if (!stored.equals(expected)) {
      throw new IllegalArgumentException(
          "immutable turn authorization snapshot differs for " + expected.turnId());
    }
  }

  private static String arrayLiteral(Collection<UUID> ids) {
    return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
  }

  private record RawEntry(
      UUID id,
      UUID sessionId,
      UUID parentEntryId,
      String kind,
      String payload,
      Instant createdAt) {}

  private record RawCommand(
      UUID threadId,
      long sequence,
      String kind,
      @Nullable String payload,
      UUID idempotencyKey,
      String requestHash,
      @Nullable UUID appliedEntryId,
      @Nullable UUID stopRequestId,
      @Nullable Instant cancelledAt,
      Instant createdAt,
      @Nullable UUID submittedBy) {}
}
