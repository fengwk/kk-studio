package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.ShellTimeouts;
import fun.fengwk.kkstudio.harness.runtime.ActiveExecutionQuery;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRouteOwnerSql;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionGrants.Check;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Evidence for env exec/cp, committed with the original REMOTE exit fact. */
public final class PostgresqlEnvOperationLedger {
  // Server-side start window with headroom over the CLI's 15-second admission timeout.
  private static final Duration EXEC_START_WINDOW = Duration.ofSeconds(25);
  private static final Duration RELAY_TICKET_TTL = Duration.ofSeconds(30);
  private static final Duration TARGET_CLOCK_ALLOWANCE = Duration.ofSeconds(20);
  private static final Duration EXEC_CLEANUP_LIMIT = Duration.ofSeconds(7);
  private static final Duration COPY_OPERATION_LIMIT = Duration.ofMinutes(30);
  private static final Duration RECEIPT_RETENTION = Duration.ofMinutes(5);
  // The CLI bounds exec registration and OPEN together with a 15-second admission timeout.
  static final Duration EXEC_START_DEADLINE = EXEC_START_WINDOW.plus(TARGET_CLOCK_ALLOWANCE);
  // Both upload OPEN and local BeginCopy are bounded by the CLI copy operation timeout.
  static final Duration COPY_START_DEADLINE =
      RELAY_TICKET_TTL.plus(TARGET_CLOCK_ALLOWANCE).plus(COPY_OPERATION_LIMIT);
  static final Duration EXEC_PROBE_WINDOW =
      EXEC_START_DEADLINE.plus(ShellTimeouts.MAX).plus(EXEC_CLEANUP_LIMIT).plus(RECEIPT_RETENTION);
  static final Duration COPY_PROBE_WINDOW = COPY_START_DEADLINE.plus(RECEIPT_RETENTION);

  public record Registration(
      UUID key,
      String requestHash,
      Long source,
      Long sourceEnvironment,
      Long turn,
      Daemon host,
      Long copyFrom) {
    public Kind kind() {
      return copyFrom == null ? Kind.EXEC : Kind.COPY;
    }
  }

  public record Admission(Operation operation, boolean created) {}

  public record Operation(
      EnvOperationKey key,
      Long sourceEnvironment,
      Long copyFrom,
      Long host,
      UUID instance,
      String outcome,
      Long exitCode,
      String requestHash) {
    public boolean matches(Kind kind, Long source, Long environment, Long turn) {
      return key.getKind() == kind
          && source.equals(key.getSourceExecutionId())
          && turn.equals(key.getControlId())
          && sourceEnvironment.equals(environment);
    }
  }

  public record Route(Long environment, UUID instance, UUID generation) {}

  private static final String OPERATION_SELECT =
      """
      select o.*,
             (select source.environment_id from harness_execution_exit source
               where source.execution_id=o.source_execution_id) as source_environment_id
      """;

  private static final String ROUTE =
      """
      select 1 from environment_connection c
       where c.environment_id=:host and c.daemon_instance_id=:instance
         and c.route_generation=:generation and c.status='READY'
         and c.lease_until > statement_timestamp() and %s
      """
          .formatted(EnvironmentRouteOwnerSql.eligible("c"));

  private final HarnessStore store;
  private final Supplier<DriverRegistry> drivers;
  private final JdbcClient jdbc;
  private final SpaceAccess access;

  public PostgresqlEnvOperationLedger(
      HarnessStore store, JdbcClient jdbc, Supplier<DriverRegistry> drivers, SpaceAccess access) {
    this.access = access;
    this.drivers = Objects.requireNonNull(drivers);
    this.store = store;
    this.jdbc = jdbc;
  }

  public Admission register(Registration intent) {
    return store.transaction(
        tx -> {
          var source = tx.exits().find(intent.source()).orElse(null);
          if (source == null
              || !EnvironmentId.of(intent.sourceEnvironment()).equals(source.environmentId())
              || (intent.kind() == Kind.EXEC
                  && intent.sourceEnvironment().equals(intent.host().environmentId()))) {
            return null;
          }
          ExecutionExitLedger.lockAncestorChain(tx, source.threadId());
          // The source tree fence serializes admissions. Return the persisted fingerprint so
          // the caller can reject mismatches and recheck visibility without issuing a grant.
          var winner = findByRequest(intent.source(), intent.key());
          if (winner.isPresent()) {
            return new Admission(winner.get(), false);
          }
          if (ActiveExecutionQuery.find(tx, intent.source(), drivers.get())
              .filter(
                  active ->
                      active.turn().controlId().equals(intent.turn())
                          && !access.revoked(active.turn()))
              .isEmpty()) {
            return null;
          }
          var parent = parent(tx, source);
          if (parent == null
              || (source.kind() == ExecutionExitKind.REMOTE && !ownsToolLease(tx, source))) {
            return null;
          }
          long id = tx.nextId();
          ExecutionExitLedger.register(
              tx,
              id,
              source.threadId(),
              source.invocationId(),
              source.attempt(),
              source.ownerLeaseToken(),
              ExecutionExitKind.REMOTE,
              parent.executionId(),
              EnvironmentId.of(intent.host().environmentId()));
          jdbc.sql(
                  """
          insert into harness_env_operation_exit(execution_id, kind, source_execution_id, request_key, request_hash,
              control_id, copy_from_environment_id, receipt_environment_id,
              receipt_daemon_instance_id, probe_until, next_probe_at)
          values (:id, :kind, :source, :key, :hash, :turn, :copyFrom, :host, :instance,
              statement_timestamp() + :window * interval '1 second', statement_timestamp())
          """)
              .param("id", id)
              .param("key", intent.key())
              .param("hash", intent.requestHash())
              .param("kind", intent.kind().name())
              .param("source", intent.source())
              .param("turn", intent.turn())
              .param("copyFrom", intent.copyFrom())
              .param("host", intent.host().environmentId())
              .param("instance", intent.host().instanceId())
              .param(
                  "window",
                  (intent.kind() == Kind.EXEC ? EXEC_PROBE_WINDOW : COPY_PROBE_WINDOW).toSeconds())
              .update();
          return new Admission(find(id).orElseThrow(), true);
        });
  }

  public Optional<Operation> findByRequest(Long source, UUID key) {
    return jdbc.sql(
            OPERATION_SELECT
                + " from harness_env_operation_exit o where o.source_execution_id=:source and o.request_key=:key")
        .param("source", source)
        .param("key", key)
        .query((rs, row) -> operation(rs))
        .optional();
  }

  public Optional<Operation> find(Long id) {
    return jdbc.sql(
            OPERATION_SELECT
                + """
        from harness_env_operation_exit o
         where o.execution_id=:id
        """)
        .param("id", id)
        .query((rs, row) -> operation(rs))
        .optional();
  }

  /** Result lookup checks the frozen turn and every operation endpoint, including after exit. */
  public Optional<Operation> visible(Long id) {
    return permitted(id, false);
  }

  /** Grant issuance and renewal require the same checks and an eligible execution exit state. */
  public Optional<Operation> authorized(Long id) {
    return permitted(id, true);
  }

  /** A re-grant can authorize a new operation, never the old one, even before a sweep. */
  private Optional<Operation> permitted(Long id, boolean requireActive) {
    record Candidate(Operation operation, Check check) {}
    return jdbc.sql(
            OPERATION_SELECT
                + ", "
                + TurnAuthorizationStore.selectColumns("a", "auth_")
                + "\n"
                + """
        from harness_env_operation_exit o
        join harness_execution_exit f on f.execution_id=o.execution_id
        join harness_entry e on e.id=f.turn_start_entry_id and e.kind in ('TURN_START','COMPACTION_START','NATIVE_LAUNCH')
        left join harness_control_authorization a on a.control_id = cast(e.payload ->> 'identity' as bigint)
          and a.session_id = e.session_id and a.control_id = o.control_id
          and a.thread_id = f.thread_id and a.thread_id = cast(e.payload ->> 'ownerThreadId' as bigint)
         where o.execution_id=:id and f.access_revoked_at is null and f.abandoned_at is null
           and (not :active or f.status in ('UNCONFIRMED', 'REMOTE_ACKNOWLEDGED'))
        """)
        .param("id", id)
        .param("active", requireActive)
        .query(
            (rs, row) -> {
              var op = operation(rs);
              if (rs.getObject("auth_control_id", Long.class) == null) {
                throw new IllegalStateException("operation turn authorization snapshot is missing");
              }
              TurnIdentity turn = TurnAuthorizationStore.mapRow(rs, "auth_");
              return new Candidate(
                  op, new Check(turn, op.host(), op.copyFrom(), rs.getLong("authorization_epoch")));
            })
        .optional()
        .filter(candidate -> !access.revoked(candidate.check()))
        .map(Candidate::operation);
  }

  /** Rechecks a local publisher under the execution fence, after both product grants are locked. */
  public boolean canPublishLocal(Long id, Operation registered) {
    Long source = registered.key().getSourceExecutionId();
    return store.transaction(
        tx -> {
          var initial = tx.exits().find(id).orElse(null);
          if (initial == null) {
            return false;
          }
          ExecutionExitLedger.lockAncestorChain(tx, initial.threadId());
          var fact = tx.exits().find(id).orElse(null);
          var operation = authorized(id).orElse(null);
          if (fact == null
              || fact.state() != ExecutionExitState.UNCONFIRMED
              || fact.accessRevokedAt() != null
              || !tx.now().isBefore(fact.registeredAt().plus(COPY_OPERATION_LIMIT))
              || operation == null
              || operation.outcome() != null
              || !registered.equals(operation)
              || operation.key().getKind() != Kind.COPY
              || !operation.host().equals(operation.sourceEnvironment())
              || ActiveExecutionQuery.find(tx, source, drivers.get())
                  .filter(
                      active ->
                          active.turn().controlId().equals(operation.key().getControlId())
                              && active
                                  .environmentId()
                                  .value()
                                  .equals(operation.sourceEnvironment()))
                  .isEmpty()) {
            return false;
          }
          var sourceFact = tx.exits().find(source).orElseThrow();
          if (sourceFact.kind() == ExecutionExitKind.REMOTE && !ownsToolLease(tx, sourceFact)) {
            return false;
          }
          return jdbc.sql(
                  """
          select 1 from environment_connection
           where environment_id=:host and daemon_instance_id=:instance and status='READY'
             and lease_until > statement_timestamp() and %s
           for share
          """
                      .formatted(EnvironmentRouteOwnerSql.eligible("environment_connection")))
              .param("host", operation.host())
              .param("instance", operation.instance())
              .query(Integer.class)
              .optional()
              .isPresent();
        });
  }

  public List<Route> dueRoutes(UUID nodeId, EnvironmentId ready) {
    return jdbc.sql(
            """
        select c.environment_id, c.daemon_instance_id, c.route_generation
          from environment_connection c cross join lateral (
            select o.next_probe_at from harness_env_operation_exit o
             where o.receipt_environment_id=c.environment_id and o.receipt_daemon_instance_id=c.daemon_instance_id
               and o.probe_until > statement_timestamp() and o.outcome is null
               and (:ready or o.next_probe_at <= statement_timestamp())
             order by o.next_probe_at, o.execution_id limit 1
          ) due
         where c.status='READY' and c.lease_until > statement_timestamp() and c.cluster_node_id=:node
           and %s and (:readyId::bigint is null or c.environment_id=:readyId::bigint)
         order by due.next_probe_at, c.environment_id limit 32
        """
                .formatted(EnvironmentRouteOwnerSql.eligible("c")))
        .param("node", nodeId)
        .param("ready", ready != null)
        .param("readyId", ready == null ? null : ready.value())
        .query(
            (rs, row) ->
                new Route(
                    id(rs, "environment_id"),
                    rs.getObject("daemon_instance_id", UUID.class),
                    rs.getObject("route_generation", UUID.class)))
        .list();
  }

  EnvOperationReceiptQuery dueQuery(Route route, boolean ready) {
    return store.readSnapshot(
        tx -> {
          var keys = dueOperations(route, ready);
          var query =
              EnvOperationReceiptQuery.newBuilder()
                  .setRequestId(UUID.randomUUID().toString())
                  .addAllOperations(keys);
          var now = tx.now();
          for (var key : keys) {
            var fact = tx.exits().find(key.getOperationId()).orElseThrow();
            var deadline = key.getKind() == Kind.EXEC ? EXEC_START_DEADLINE : COPY_START_DEADLINE;
            var source = key.getSourceExecutionId();
            var turn = key.getControlId();
            if (!now.isBefore(fact.registeredAt().plus(deadline))
                || ActiveExecutionQuery.find(tx, source, drivers.get())
                    .filter(active -> active.turn().controlId().equals(turn))
                    .isEmpty()) {
              query.addSettleOperationIds(key.getOperationId());
            }
          }
          return query.build();
        });
  }

  private List<EnvOperationKey> dueOperations(Route route, boolean ready) {
    return jdbc.sql(
            OPERATION_SELECT
                + """
        from harness_env_operation_exit o
         where receipt_environment_id=:host and receipt_daemon_instance_id=:instance
           and probe_until > statement_timestamp() and outcome is null
           and (:ready or next_probe_at <= statement_timestamp())
         order by next_probe_at, execution_id limit 32
        """)
        .param("host", route.environment())
        .param("instance", route.instance())
        .param("ready", ready)
        .query((rs, row) -> operation(rs).key())
        .list();
  }

  public void defer(Route route, EnvOperationKey key) {
    jdbc.sql(
            """
        update harness_env_operation_exit
           set updated_at = current_timestamp, next_probe_at=statement_timestamp() + least(15, 1 << probe_attempt::integer) * interval '1 second',
               probe_attempt=least(4, probe_attempt+1)
         where execution_id=:id and outcome is null and receipt_daemon_instance_id=:instance
           and exists (
        """
                + ROUTE
                + ")")
        .param("id", key.getOperationId())
        .param("host", route.environment())
        .param("instance", route.instance())
        .param("generation", route.generation())
        .update();
  }

  public void accept(Route route, EnvOperationReceipt receipt) {
    var key = receipt.getOperation();
    String outcome =
        receipt.hasExec() ? receipt.getExec().getState().name() : receipt.getCopy().name();
    if ("UNKNOWN".equals(outcome) || "RUNNING".equals(outcome) || "PENDING".equals(outcome)) {
      defer(route, key);
    } else {
      Long code =
          receipt.hasExec() && receipt.getExec().hasExitCode()
              ? Integer.toUnsignedLong(receipt.getExec().getExitCode())
              : null;
      settle(key.getOperationId(), op -> op.key().equals(key), route, outcome, code);
    }
  }

  public boolean notStarted(Long id, Kind kind, Long source, Long environment, Long turn) {
    return settle(id, op -> op.matches(kind, source, environment, turn), null, "NOT_STARTED", null);
  }

  private boolean settle(
      Long id, Predicate<Operation> matches, Route route, String outcome, Long code) {
    return store.transaction(
        tx -> {
          var fact = tx.exits().find(id).orElse(null);
          if (fact == null) {
            return false;
          }
          ExecutionExitLedger.lockAncestorChain(tx, fact.threadId());
          var operation = find(id).orElse(null);
          if (operation == null || !matches.test(operation)) {
            return false;
          }
          if (operation.outcome() != null) {
            return operation.outcome().equals(outcome)
                && Objects.equals(operation.exitCode(), code);
          }
          if (route != null
              && (!operation.host().equals(route.environment())
                  || !operation.instance().equals(route.instance()))) {
            return false;
          }
          String filter =
              route == null
                  ? ""
                  : " and probe_until > statement_timestamp() and receipt_daemon_instance_id=:instance and exists ("
                      + ROUTE
                      + ")";
          var update =
              jdbc.sql(
                      """
          update harness_env_operation_exit set updated_at = current_timestamp, outcome=:outcome, exit_code=:code
           where execution_id=:id and outcome is null
          """
                          + filter)
                  .param("outcome", outcome)
                  .param("code", code)
                  .param("id", id);
          if (route != null) {
            update
                .param("host", route.environment())
                .param("instance", route.instance())
                .param("generation", route.generation());
          }
          if (update.update() != 1) {
            return false;
          }
          var confirmation =
              ExecutionExitLedger.confirm(
                      tx,
                      fact,
                      "NOT_STARTED".equals(outcome)
                          ? ExecutionExitState.NOT_STARTED
                          : ExecutionExitState.REMOTE_ACKNOWLEDGED,
                      tx.now())
                  .orElseThrow();
          ExecutionExitLedger.advanceAfterConfirmation(
              tx, fact.threadId(), confirmation, drivers.get());
          return true;
        });
  }

  private static Operation operation(ResultSet rs) throws SQLException {
    var key =
        EnvOperationKey.newBuilder()
            .setKind(Kind.valueOf(rs.getString("kind")))
            .setOperationId(id(rs, "execution_id"))
            .setSourceExecutionId(id(rs, "source_execution_id"))
            .setControlId(id(rs, "control_id"))
            .build();
    return new Operation(
        key,
        id(rs, "source_environment_id"),
        id(rs, "copy_from_environment_id"),
        id(rs, "receipt_environment_id"),
        rs.getObject("receipt_daemon_instance_id", UUID.class),
        rs.getString("outcome"),
        rs.getObject("exit_code", Long.class),
        rs.getString("request_hash"));
  }

  private static Long id(ResultSet rs, String column) throws SQLException {
    return rs.getObject(column, Long.class);
  }

  private static boolean ownsToolLease(HarnessStore.Transaction tx, ExecutionExitFact source) {
    var invocation = tx.tools().find(source.invocationId()).orElse(null);
    return invocation != null
        && tx.tools().lockByAssistantEntry(invocation.assistantEntryId()).stream()
            .anyMatch(
                tool ->
                    tool.id().equals(source.invocationId())
                        && tool.status() == ToolInvocationStatus.RUNNING
                        && tool.attempt() == source.attempt())
        && tx.work()
            .lockOwnedBy(
                new WorkTarget(WorkTargetType.TOOL, source.invocationId()),
                source.ownerLeaseToken())
            .isPresent();
  }

  private static ExecutionExitFact parent(HarnessStore.Transaction tx, ExecutionExitFact source) {
    if (source.kind() == ExecutionExitKind.LOCAL_EXECUTION) {
      return source;
    }
    if (source.kind() != ExecutionExitKind.REMOTE) {
      return null;
    }
    var parent = tx.exits().find(source.parentExecutionId()).orElse(null);
    var invocation = tx.tools().find(source.invocationId()).orElse(null);
    if (parent == null
        || parent.kind() != ExecutionExitKind.TOOL
        || invocation == null
        || !BuiltinTools.SHELL.equals(invocation.call().toolName())
        || !source.environmentId().equals(invocation.requiredEnvironmentId())) {
      return null;
    }
    try {
      source.requireRemoteParent(parent);
      return parent;
    } catch (IllegalArgumentException invalidParent) {
      return null;
    }
  }
}
