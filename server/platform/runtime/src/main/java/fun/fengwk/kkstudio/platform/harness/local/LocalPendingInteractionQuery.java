package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.LocalQuestion.AnswerStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads pending Local questions and approvals from the worker journal, within the interaction page
 * snapshot.
 */
@Repository
public class LocalPendingInteractionQuery {
  private final JdbcTemplate jdbc;

  public LocalPendingInteractionQuery(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Target(Long threadId, Long runId, Long launchEntryId) {}

  /** Discovery only: also finds decided approvals and exact Local answer replays. */
  public Optional<Target> findTarget(Long root, Long interaction, UUID key, boolean approval) {
    String predicate =
        approval
            ? """
          exists (select 1 from jsonb_each(coalesce(l.journal -> 'approvals', '{}'::jsonb)) item
                  where item.value ->> 'interactionId' = ?)
          """
            : """
          ((jsonb_exists(l.journal, 'question') and l.journal ->> 'questionInteractionId' = ?)
           or l.journal -> 'answerAttempts' -> cast(? as text) ->> 'interactionId' = ?)
          """;
    Object[] params =
        approval
            ? new Object[] {root, interaction.toString()}
            : new Object[] {root, interaction.toString(), key.toString(), interaction.toString()};
    return DataAccessUtils.optionalResult(
        jdbc.query(
            """
        select l.thread_id, l.id, l.launch_entry_id
        from harness_thread t join local_execution l on l.thread_id = t.id and l.session_id = t.session_id
        where t.root_thread_id = ? and %s
        """
                .formatted(predicate),
            (row, index) ->
                new Target(
                    row.getObject("thread_id", Long.class),
                    row.getObject("id", Long.class),
                    row.getObject("launch_entry_id", Long.class)),
            params));
  }

  public List<Question> questions(
      Long actorId,
      @Nullable Long root,
      @Nullable Instant afterTime,
      @Nullable Long afterId,
      int limit) {
    return jdbc.query(
        """
        select control_id, run_id, thread_id, session_id, interaction_id, created_at,
               frame ->> 'requestId' as question_id, frame ->> 'question' as arguments_json,
               attempt_id, answer_status
        from (
          select a.control_id,
                 l.id as run_id, l.thread_id, l.session_id,
                 cast(l.journal #>> '{questionInteractionId}' as bigint) as interaction_id,
                 cast(l.journal #>> '{questionCreatedAt}' as bigint) as created_at,
                 l.journal #> '{question}' as frame,
                 l.journal #>> '{answerRequestId}' as attempt_id,
                 l.journal #> '{answerAttempts}'
                   -> (l.journal #>> '{answerRequestId}') ->> 'status' as answer_status
          from local_execution l
          join harness_entry e on e.id = l.launch_entry_id and e.session_id = l.session_id
          join harness_thread t on t.id = l.thread_id and t.session_id = e.session_id
          join harness_control_authorization a on a.control_id = cast(e.payload ->> 'identity' as bigint)
            and a.session_id = e.session_id
            and a.thread_id = l.thread_id
            and a.thread_id = cast(e.payload ->> 'ownerThreadId' as bigint)
          where l.terminal_status is null and t.execution_control = 'RUNNABLE'
            and a.actor_id = ?
            and (cast(? as bigint) is null or t.root_thread_id = ?)
        ) pending
        where jsonb_typeof(frame #> '{question,questions}') = 'array'
          and frame ->> 'requestId' <> ''
          and (cast(? as bigint) is null or (created_at, interaction_id) > (?, ?))
        order by created_at, interaction_id
        limit ?
        """,
        (rs, index) ->
            new Question(
                rs.getObject("control_id", Long.class),
                rs.getObject("run_id", Long.class),
                rs.getObject("thread_id", Long.class),
                rs.getObject("session_id", Long.class),
                rs.getObject("interaction_id", Long.class),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                rs.getString("question_id"),
                projectionStatus(rs.getString("attempt_id"), rs.getString("answer_status")),
                rs.getString("attempt_id"),
                rs.getString("arguments_json")),
        actorId,
        root,
        root,
        afterTime == null ? null : afterTime.toEpochMilli(),
        afterTime == null ? null : afterTime.toEpochMilli(),
        afterId,
        limit);
  }

  /** Decided approvals are no longer pending, even before the native program confirms them. */
  public List<Approval> approvals(
      Long actorId,
      @Nullable Long root,
      @Nullable Instant afterTime,
      @Nullable Long afterId,
      int limit) {
    return jdbc.query(
        """
        select pending.* from (
          select a.control_id, l.id as run_id, l.thread_id, l.session_id,
                 item.key as approval_id, item.value as entry,
                 cast(item.value ->> 'interactionId' as bigint) as interaction_id,
                 cast(item.value ->> 'createdAt' as bigint) as created_at
          from local_execution l
          join harness_entry e on e.id = l.launch_entry_id and e.session_id = l.session_id
          join harness_thread t on t.id = l.thread_id and t.session_id = e.session_id
          join harness_control_authorization a on a.control_id = cast(e.payload ->> 'identity' as bigint)
            and a.session_id = e.session_id
            and a.thread_id = l.thread_id
            and a.thread_id = cast(e.payload ->> 'ownerThreadId' as bigint)
          cross join lateral jsonb_each(coalesce(l.journal -> 'approvals', '{}'::jsonb)) item
          where l.terminal_status is null and t.execution_control = 'RUNNABLE'
            and not jsonb_exists(item.value, 'decision')
            and a.actor_id = ?
            and (cast(? as bigint) is null or t.root_thread_id = ?)
        ) pending
        where (cast(? as bigint) is null or (created_at, interaction_id) > (?, ?))
        order by created_at, interaction_id
        limit ?
        """,
        (rs, index) -> {
          var entry = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, rs.getString("entry"));
          return new Approval(
              rs.getObject("control_id", Long.class),
              rs.getObject("run_id", Long.class),
              rs.getObject("thread_id", Long.class),
              rs.getObject("session_id", Long.class),
              rs.getObject("interaction_id", Long.class),
              Instant.ofEpochMilli(rs.getLong("created_at")),
              rs.getString("approval_id"),
              entry);
        },
        actorId,
        root,
        root,
        afterTime == null ? null : afterTime.toEpochMilli(),
        afterTime == null ? null : afterTime.toEpochMilli(),
        afterId,
        limit);
  }

  private static AnswerStatus projectionStatus(
      @Nullable String attemptId, @Nullable String status) {
    if (status == null) {
      if (attemptId != null) {
        throw new IllegalStateException("Pending Local answer request has no status");
      }
      return AnswerStatus.UNANSWERED;
    }
    return switch (status) {
      case "PENDING" -> AnswerStatus.PENDING;
      case "UNKNOWN" -> AnswerStatus.UNKNOWN;
      case "REJECTED" -> AnswerStatus.REJECTED;
      default -> throw new IllegalStateException("Invalid pending Local answer status: " + status);
    };
  }

  /** One pending native interaction of a run. */
  public sealed interface Row permits Question, Approval {
    Long controlId();

    Long threadId();

    Long interactionId();

    Instant createdAt();
  }

  /** {@code entry} is the {@link LocalApprovalJournal} record. */
  public record Approval(
      Long controlId,
      Long runId,
      Long threadId,
      Long sessionId,
      Long interactionId,
      Instant createdAt,
      String approvalId,
      JsonNode entry)
      implements Row {}

  public record Question(
      Long controlId,
      Long runId,
      Long threadId,
      Long sessionId,
      Long interactionId,
      Instant createdAt,
      String questionId,
      AnswerStatus answerStatus,
      @Nullable String answerRequestId,
      String argumentsJson)
      implements Row {}
}
