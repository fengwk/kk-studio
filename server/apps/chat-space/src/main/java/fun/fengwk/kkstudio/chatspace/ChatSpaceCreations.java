package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Durable creation receipt and the lease fence for preparing its original target. */
@Service
public class ChatSpaceCreations {
  public enum Kind {
    SESSION,
    FORK,
    BRANCH,
    SCHEDULE
  }

  public enum State {
    PREPARING,
    ACCEPTED,
    ABORTED,
    DELETED
  }

  record CheckoutIntent(
      HostStamp host,
      @Nullable Long sourceHead,
      @Nullable String fromCommit,
      boolean currentFiles) {
    void requireSourceHead(@Nullable Long head) {
      if (!Objects.equals(sourceHead, head)) {
        throw DomainException.conflict("TURN_HEAD_CHANGED", "Source Thread head changed");
      }
    }
  }

  public record Reservation(
      Long spaceId,
      Long actorUserId,
      Kind kind,
      Long scopeId,
      UUID requestKey,
      String requestHash,
      Long sessionId,
      Long threadId,
      @Nullable UUID ownerToken,
      @Nullable Instant leaseUntil,
      State state,
      @Nullable CheckoutIntent checkoutIntent) {
    boolean recovering() {
      return ownerToken != null && checkoutIntent != null;
    }
  }

  private final JdbcClient jdbc;
  private final IdGenerator ids;
  private final TransactionTemplate transactions;
  private final TransactionTemplate intentWrites;

  public ChatSpaceCreations(
      JdbcClient jdbc, PlatformTransactionManager transactionManager, IdGenerator ids) {
    this.jdbc = jdbc;
    this.ids = ids;
    this.transactions = new TransactionTemplate(transactionManager);
    transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    this.intentWrites = new TransactionTemplate(transactionManager);
  }

  static void requireOutsideTransaction() {
    // Even an empty Spring transaction synchronization scope prevents host workspace I/O.
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalTransactionStateException(
          "Creation requires a committed reservation before host preparation");
    }
  }

  /** Only the insert winner may write to the host; a takeover can only verify the old checkout. */
  public Reservation reserve(
      Long spaceId,
      Long actorUserId,
      Kind kind,
      Long scopeId,
      UUID requestKey,
      String requestHash,
      @Nullable Long existingSessionId,
      @Nullable Long managedEnvironment) {
    requirePositive(spaceId, "spaceId");
    requirePositive(actorUserId, "actorUserId");
    requirePositive(scopeId, "scopeId");
    if (kind == null || requestKey == null) {
      throw DomainException.validation("creation", "kind and request key are required");
    }
    if (requestHash == null || !requestHash.matches("[0-9a-f]{64}")) {
      throw DomainException.validation("requestHash", "requestHash must be a lowercase SHA-256");
    }
    if (kind == Kind.BRANCH || existingSessionId != null) {
      requirePositive(existingSessionId, "existingSessionId");
    }
    if ((kind == Kind.SESSION || kind == Kind.FORK)
        && (existingSessionId != null || !spaceId.equals(scopeId))) {
      throw DomainException.validation(
          "creation", "Session and Fork require a new session in the target space");
    }
    return Objects.requireNonNull(
        transactions.execute(
            status -> {
              var result = readLocked(spaceId, actorUserId, kind, scopeId, requestKey, null);
              UUID owner = UUID.randomUUID();
              if (result == null) {
                int inserted =
                    jdbc.sql(
                            """
                        insert into chat_space_creation
                          (space_id, actor_user_id, kind, scope_id, request_key, request_hash,
                           session_id, thread_id, owner_token, lease_until, state)
                        values (:space, :actor, :kind, :scope, :key, :hash,
                                :session, :thread, :owner, clock_timestamp() + interval '2 minutes', 'PREPARING')
                        on conflict (space_id, actor_user_id, kind, scope_id, request_key) do nothing
                        """)
                        .param("space", spaceId)
                        .param("actor", actorUserId)
                        .param("kind", kind.name())
                        .param("scope", scopeId)
                        .param("key", requestKey)
                        .param("hash", requestHash)
                        .param(
                            "session", existingSessionId == null ? ids.nextId() : existingSessionId)
                        .param("thread", ids.nextId())
                        .param("owner", owner)
                        .update();
                // READ COMMITTED sees the concurrent winner in a separate statement.
                result =
                    Objects.requireNonNull(
                        readLocked(
                            spaceId,
                            actorUserId,
                            kind,
                            scopeId,
                            requestKey,
                            inserted == 1 ? owner : null));
                if (inserted == 1) {
                  return result;
                }
              }
              if (!requestHash.equals(result.requestHash())) {
                throw DomainException.conflict(
                    "IDEMPOTENCY_KEY_REUSED", "Creation key already used for a different request");
              }
              switch (result.state()) {
                case PREPARING -> {
                  var intent = result.checkoutIntent();
                  if (intent != null
                      && Objects.equals(managedEnvironment, intent.host().environmentId().value())
                      && (existingSessionId == null
                          || existingSessionId.equals(result.sessionId()))) {
                    // The original digest, target and intent were read under the row lock above.
                    int updated =
                        jdbc.sql(
                                """
                        update chat_space_creation set owner_token=:owner,
                          lease_until=clock_timestamp() + interval '2 minutes', updated_at=clock_timestamp()
                        where thread_id=:thread and lease_until <= clock_timestamp()
                        """)
                            .param("owner", owner)
                            .param("thread", result.threadId())
                            .update();
                    if (updated == 1) {
                      return Objects.requireNonNull(
                          readLocked(spaceId, actorUserId, kind, scopeId, requestKey, owner));
                    }
                  }
                  throw DomainException.conflict(
                      "CREATION_IN_PROGRESS", "Creation result is not known yet");
                }
                case ABORTED -> throw DomainException.conflict(
                    "CREATION_ABORTED", "Creation was aborted");
                case DELETED -> throw DomainException.notFound("session");
                case ACCEPTED -> {
                  // The caller has locked current authorizations; never replay a hidden placement.
                  if (jdbc.sql(
                          """
                      select 1 from chat_space_session s join chat_space_group g on g.id=s.group_id
                      where s.space_id=:space and s.session_id=:session and g.kind <> 'TRASH' for share of s
                      """)
                      .param("space", spaceId)
                      .param("session", result.sessionId())
                      .query(Integer.class)
                      .optional()
                      .isEmpty()) {
                    throw DomainException.notFound("session");
                  }
                }
              }
              return result;
            }));
  }

  /** Internal lookup under the caller's locks. Never disclose another preparer's token. */
  public @Nullable Reservation find(
      Long spaceId, Long actorUserId, Kind kind, Long scopeId, UUID requestKey) {
    return transactions.execute(
        status -> readLocked(spaceId, actorUserId, kind, scopeId, requestKey, null));
  }

  private @Nullable Reservation readLocked(
      Long spaceId,
      Long actorUserId,
      Kind kind,
      Long scopeId,
      UUID requestKey,
      @Nullable UUID owner) {
    return jdbc.sql(
            """
        select request_hash, session_id, thread_id, lease_until, state,
          checkout_environment_id, checkout_daemon_instance_id, checkout_source_head,
          checkout_from_commit, checkout_current_files
        from chat_space_creation
        where space_id=:space and actor_user_id=:actor and kind=:kind and scope_id=:scope
          and request_key=:key for update
        """)
        .param("space", spaceId)
        .param("actor", actorUserId)
        .param("kind", kind.name())
        .param("scope", scopeId)
        .param("key", requestKey)
        .query(
            (rs, row) -> {
              var lease = rs.getObject("lease_until", OffsetDateTime.class);
              Long environment = rs.getObject("checkout_environment_id", Long.class);
              var intent =
                  environment == null
                      ? null
                      : new CheckoutIntent(
                          new HostStamp(
                              EnvironmentId.of(environment),
                              rs.getObject("checkout_daemon_instance_id", UUID.class)),
                          rs.getObject("checkout_source_head", Long.class),
                          rs.getString("checkout_from_commit"),
                          rs.getBoolean("checkout_current_files"));
              return new Reservation(
                  spaceId,
                  actorUserId,
                  kind,
                  scopeId,
                  requestKey,
                  rs.getString("request_hash"),
                  rs.getLong("session_id"),
                  rs.getLong("thread_id"),
                  owner,
                  lease == null ? null : lease.toInstant(),
                  State.valueOf(rs.getString("state")),
                  intent);
            })
        .optional()
        .orElse(null);
  }

  /** Commit the exact checkout intent before issuing the host write. */
  void recordCheckout(Reservation reservation, CheckoutIntent intent) {
    requireOutsideTransaction();
    if (reservation.recovering()) {
      throw leaseLost();
    }
    intentWrites.executeWithoutResult(
        status -> {
          int updated =
              ownedUpdate(
                      reservation,
                      """
          checkout_environment_id=:environment, checkout_daemon_instance_id=:daemon,
          checkout_source_head=:head, checkout_from_commit=:commit, checkout_current_files=:current
          """,
                      "")
                  .param("environment", intent.host().environmentId().value())
                  .param("daemon", intent.host().daemonInstanceId())
                  .param("head", intent.sourceHead())
                  .param("commit", intent.fromCommit())
                  .param("current", intent.currentFiles())
                  .update();
          requireUpdated(updated);
        });
  }

  /** Advisory check before host I/O; acceptance still fences the lease in its write transaction. */
  void requireOwned(Reservation reservation) {
    if (!jdbc.sql(
            """
        select exists(select 1 from chat_space_creation
        where thread_id=:thread and session_id=:session and state='PREPARING'
          and owner_token=:owner and lease_until > clock_timestamp())
        """)
        .param("thread", reservation.threadId())
        .param("session", reservation.sessionId())
        .param("owner", reservation.ownerToken())
        .query(Boolean.class)
        .single()) {
      throw leaseLost();
    }
  }

  public void markAccepted(Reservation reservation) {
    transition(reservation, State.ACCEPTED);
  }

  public void markAborted(Reservation reservation) {
    transition(reservation, State.ABORTED);
  }

  public void markDeleted(List<Long> sessionIds) {
    transactions.executeWithoutResult(
        status -> {
          if (!sessionIds.isEmpty()) {
            jdbc.sql(
                    """
                update chat_space_creation set state='DELETED', updated_at=clock_timestamp()
                where session_id in (:ids) and state='ACCEPTED'
                """)
                .param("ids", sessionIds)
                .update();
          }
        });
  }

  private void transition(Reservation reservation, State state) {
    transactions.executeWithoutResult(
        status ->
            requireUpdated(
                ownedUpdate(
                        reservation,
                        """
            state=:state, owner_token=null, lease_until=null, checkout_environment_id=null,
            checkout_daemon_instance_id=null, checkout_source_head=null,
            checkout_from_commit=null, checkout_current_files=null
            """,
                        state == State.ABORTED ? "and c.checkout_environment_id is null" : "")
                    .param("state", state.name())
                    .update()));
  }

  private JdbcClient.StatementSpec ownedUpdate(
      Reservation reservation, String changes, String condition) {
    // Check the database clock after locking, not before a possible wait on the receipt.
    return jdbc.sql(
            """
        with locked as materialized (
          select thread_id, lease_until from chat_space_creation
          where thread_id=:thread and session_id=:session and state='PREPARING'
            and owner_token=:owner for update
        )
        update chat_space_creation c set updated_at=clock_timestamp(), %s
        from locked where c.thread_id=locked.thread_id and locked.lease_until > clock_timestamp() %s
        """
                .formatted(changes, condition))
        .param("thread", reservation.threadId())
        .param("session", reservation.sessionId())
        .param("owner", reservation.ownerToken());
  }

  private static void requireUpdated(int updated) {
    if (updated != 1) {
      throw leaseLost();
    }
  }

  private static DomainException leaseLost() {
    return DomainException.conflict(
        "CREATION_LEASE_LOST", "Creation reservation is no longer owned");
  }

  private static void requirePositive(Long value, String name) {
    if (value == null || value <= 0) {
      throw DomainException.validation(name, name + " must be positive");
    }
  }
}
