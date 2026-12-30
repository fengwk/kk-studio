package fun.fengwk.kkstudio.chatspace;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;

/** Durable reservation and replay record for cross-transaction ChatSpace creation. */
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

  public record Reservation(
      Long spaceId,
      Long actorUserId,
      Kind kind,
      Long scopeId,
      UUID requestKey,
      String requestHash,
      Long sessionId,
      Long threadId,
      UUID ownerToken,
      Instant leaseUntil,
      State state,
      boolean newlyReserved) {}

  private final JdbcClient jdbc;
  private final IdGenerator ids;
  private final TransactionTemplate transactions;

  public ChatSpaceCreations(
      JdbcClient jdbc, PlatformTransactionManager transactionManager, IdGenerator ids) {
    this.jdbc = jdbc;
    this.ids = ids;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Atomically reserves a target. A losing concurrent caller receives the winner's target. */
  public Reservation reserve(
      Long spaceId,
      Long actorUserId,
      Kind kind,
      Long scopeId,
      UUID requestKey,
      String requestHash,
      Duration lease,
      UUID ownerToken) {
    requirePositive(spaceId, "spaceId");
    requirePositive(actorUserId, "actorUserId");
    requirePositive(scopeId, "scopeId");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(requestKey, "requestKey");
    Objects.requireNonNull(ownerToken, "ownerToken");
    if (requestHash == null || !requestHash.matches("[0-9a-f]{64}")) {
      throw DomainException.validation("requestHash", "requestHash must be a lowercase SHA-256");
    }
    if (lease == null || lease.isNegative() || lease.isZero()) {
      throw DomainException.validation("lease", "lease must be positive");
    }
    return Objects.requireNonNull(
        transactions.execute(
            status -> {
              var existing = findForUpdate(spaceId, actorUserId, kind, scopeId, requestKey);
              if (existing != null) {
                if (!requestHash.equals(existing.requestHash())) {
                  throw DomainException.conflict(
                      "IDEMPOTENCY_KEY_REUSED", "Creation key already used for a different request");
                }
                return existing;
              }
              long sessionId = ids.nextId();
              long threadId = ids.nextId();
              Instant until = Instant.now().plus(lease);
              jdbc.sql(
                      """
                      insert into chat_space_creation
                        (space_id, actor_user_id, kind, scope_id, request_key, request_hash,
                         session_id, thread_id, owner_token, lease_until, state)
                      values (:space, :actor, :kind, :scope, :key, :hash,
                              :session, :thread, :owner, :until, 'PREPARING')
                      """)
                  .param("space", spaceId)
                  .param("actor", actorUserId)
                  .param("kind", kind.name())
                  .param("scope", scopeId)
                  .param("key", requestKey)
                  .param("hash", requestHash)
                  .param("session", sessionId)
                  .param("thread", threadId)
                  .param("owner", ownerToken)
                  .param("until", until)
                  .update();
              return new Reservation(
                  spaceId,
                  actorUserId,
                  kind,
                  scopeId,
                  requestKey,
                  requestHash,
                  sessionId,
                  threadId,
                  ownerToken,
                  until,
                  State.PREPARING,
                  true);
            }));
  }

  public Reservation find(
      Long spaceId, Long actorUserId, Kind kind, Long scopeId, UUID requestKey) {
    return findForUpdate(spaceId, actorUserId, kind, scopeId, requestKey);
  }

  public void markAccepted(Reservation reservation) {
    transition(reservation, State.ACCEPTED);
  }

  public void markAborted(Reservation reservation) {
    transition(reservation, State.ABORTED);
  }

  /** Retains the request tombstone when the accepted target is permanently deleted. */
  public void markDeleted(java.util.List<Long> sessionIds) {
    if (sessionIds == null || sessionIds.isEmpty()) {
      return;
    }
    jdbc.sql(
            "update chat_space_creation set state = 'DELETED', owner_token = null, lease_until = null, updated_at = current_timestamp where session_id in (:ids) and state = 'ACCEPTED'")
        .param("ids", sessionIds)
        .update();
  }

  private void transition(Reservation reservation, State state) {
    int updated =
        jdbc.sql(
                "update chat_space_creation set state = :state, owner_token = null, lease_until = null, updated_at = current_timestamp where space_id = :space and actor_user_id = :actor and kind = :kind and scope_id = :scope and request_key = :key and state = 'PREPARING' and owner_token = :owner")
            .param("state", state.name())
            .param("space", reservation.spaceId())
            .param("actor", reservation.actorUserId())
            .param("kind", reservation.kind().name())
            .param("scope", reservation.scopeId())
            .param("key", reservation.requestKey())
            .param("owner", reservation.ownerToken())
            .update();
    if (updated != 1) {
      throw DomainException.conflict("CREATION_LEASE_LOST", "Creation reservation is no longer owned");
    }
  }

  private Reservation findForUpdate(
      Long spaceId, Long actorUserId, Kind kind, Long scopeId, UUID requestKey) {
    return jdbc.sql(
            "select space_id, actor_user_id, kind, scope_id, request_key, request_hash, session_id, thread_id, owner_token, lease_until, state from chat_space_creation where space_id = :space and actor_user_id = :actor and kind = :kind and scope_id = :scope and request_key = :key for update")
        .param("space", spaceId)
        .param("actor", actorUserId)
        .param("kind", kind.name())
        .param("scope", scopeId)
        .param("key", requestKey)
        .query((rs, row) ->
            new Reservation(
                rs.getLong("space_id"),
                rs.getLong("actor_user_id"),
                Kind.valueOf(rs.getString("kind")),
                rs.getLong("scope_id"),
                rs.getObject("request_key", UUID.class),
                rs.getString("request_hash"),
                rs.getLong("session_id"),
                rs.getLong("thread_id"),
                rs.getObject("owner_token", UUID.class),
                rs.getObject("lease_until", Instant.class),
                State.valueOf(rs.getString("state")),
                false))
        .optional()
        .orElse(null);
  }

  private static void requirePositive(Long value, String name) {
    if (value == null || value <= 0) {
      throw DomainException.validation(name, name + " must be positive");
    }
  }
}
