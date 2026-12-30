package fun.fengwk.kkstudio.platform.account;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.platform.account.dto.CliConfirmationDTO;

import java.util.UUID;

/** The command receives a preview URL. Only the signed-in user can issue a single-use code. */
@Service
public class CliConfirmations {
  public record Action(
      Long actor,
      Long executionId,
      String operation,
      Long targetId,
      String name,
      @Nullable Long version,
      @Nullable Long recipientId,
      @Nullable Boolean lastBranch) {}

  public record Pending(boolean confirmationRequired, String requestId, String confirmationPath) {}

  private final JdbcClient jdbc;

  public CliConfirmations(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional
  public Pending request(Action action) {
    UUID request = UUID.randomUUID();
    jdbc.sql("delete from user_cli_confirmation where expires_at <= statement_timestamp()")
        .update();
    jdbc.sql(
            """
          insert into user_cli_confirmation
            (request_id, user_id, execution_id, operation, target_id, name, version, recipient_id, last_branch, expires_at)
          values (?, ?, ?, ?, ?, ?, ?, ?, ?, clock_timestamp() + interval '5 minutes')
          on conflict (user_id, execution_id, operation, target_id) do update set
            updated_at=current_timestamp, request_id=excluded.request_id, name=excluded.name,
            version=excluded.version, recipient_id=excluded.recipient_id, last_branch=excluded.last_branch,
            expires_at=excluded.expires_at, token_hash=null
          """)
        .params(
            request,
            action.actor(),
            action.executionId(),
            action.operation(),
            action.targetId(),
            action.name(),
            action.version(),
            action.recipientId(),
            action.lastBranch())
        .update();
    return new Pending(true, request.toString(), "/confirm-cli/" + request);
  }

  public CliConfirmationDTO inspect(Long user, UUID request) {
    return jdbc.sql(
            """
        select operation, target_id, name, recipient_id, last_branch, expires_at
        from user_cli_confirmation
        where user_id=? and request_id=? and expires_at > clock_timestamp() and token_hash is null
        """)
        .params(user, request)
        .query(
            (rs, row) ->
                new CliConfirmationDTO(
                    rs.getString("operation"),
                    rs.getString("target_id"),
                    rs.getString("name"),
                    rs.getString("recipient_id"),
                    rs.getObject("last_branch", Boolean.class),
                    rs.getTimestamp("expires_at").toInstant()))
        .optional()
        .orElseThrow(CliConfirmations::missing);
  }

  @Transactional
  public String approve(Long user, UUID request, String name) {
    String token = UUID.randomUUID().toString();
    int confirmed =
        jdbc.sql(
                """
        update user_cli_confirmation set token_hash=?, updated_at=current_timestamp
        where user_id=? and request_id=? and token_hash is null and expires_at > clock_timestamp() and name=?
        """)
            .params(Sha256.hex(token), user, request, name)
            .update();
    if (confirmed != 1) {
      throw missing();
    }
    return token;
  }

  /**
   * Called after checking current permissions, with the target locked in the mutation transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void consume(Action action, String confirmation) {
    if (Uuids.parseCanonicalOrNull(confirmation) == null
        || jdbc.sql(
                    """
        delete from user_cli_confirmation
        where user_id=? and execution_id=? and operation=? and target_id=? and name=?
          and version is not distinct from ? and recipient_id is not distinct from ?
          and last_branch is not distinct from ? and token_hash=? and expires_at > clock_timestamp()
        """)
                .params(
                    action.actor(),
                    action.executionId(),
                    action.operation(),
                    action.targetId(),
                    action.name(),
                    action.version(),
                    action.recipientId(),
                    action.lastBranch(),
                    Sha256.hex(confirmation))
                .update()
            != 1) {
      throw DomainException.forbidden(
          "USER_CONFIRMATION_REQUIRED", "Confirm this action in the web app");
    }
  }

  private static DomainException missing() {
    return DomainException.notFound("cli-confirmation");
  }
}
