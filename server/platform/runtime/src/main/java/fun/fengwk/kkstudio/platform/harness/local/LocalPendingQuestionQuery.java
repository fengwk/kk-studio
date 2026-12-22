package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO.LocalQuestion.AnswerStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Reads pending Local questions from the worker journal, within the interaction page snapshot. */
@Repository
public class LocalPendingQuestionQuery {
  private final JdbcTemplate jdbc;

  public LocalPendingQuestionQuery(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public List<Row> page(
      UUID actorId, @Nullable UUID root, Instant afterTime, UUID afterId, int limit) {
    return jdbc.query(
        """
        select turn_id, run_id, thread_id, session_id, interaction_id, created_at,
               frame ->> 'requestId' as question_id, frame ->> 'question' as arguments_json,
               attempt_id, answer_status
        from (
          select cast(e.payload #>> '{identity,turnId}' as uuid) as turn_id,
                 l.id as run_id, l.thread_id, l.session_id,
                 cast(l.journal #>> '{questionInteractionId}' as uuid) as interaction_id,
                 cast(l.journal #>> '{questionCreatedAt}' as bigint) as created_at,
                 l.journal #> '{question}' as frame,
                 l.journal #>> '{answerRequestId}' as attempt_id,
                 l.journal #> '{answerAttempts}'
                   -> (l.journal #>> '{answerRequestId}') ->> 'status' as answer_status
          from local_turn_execution l
          join harness_entry e on e.id = l.turn_start_entry_id
          join harness_thread t on t.id = l.thread_id
          where l.terminal_status is null and t.execution_control = 'RUNNABLE'
            and e.payload #>> '{identity,actorId}' = ?
            and (cast(? as uuid) is null or t.root_thread_id = ?)
        ) pending
        where jsonb_typeof(frame #> '{question,questions}') = 'array'
          and frame ->> 'requestId' <> ''
          and (created_at, interaction_id) > (?, ?)
        order by created_at, interaction_id
        limit ?
        """,
        (rs, index) ->
            new Row(
                rs.getObject("turn_id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getObject("thread_id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getObject("interaction_id", UUID.class),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                rs.getString("question_id"),
                projectionStatus(rs.getString("attempt_id"), rs.getString("answer_status")),
                rs.getString("attempt_id"),
                rs.getString("arguments_json")),
        actorId.toString(),
        root,
        root,
        afterTime.toEpochMilli(),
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

  public record Row(
      UUID turnId,
      UUID runId,
      UUID threadId,
      UUID sessionId,
      UUID interactionId,
      Instant createdAt,
      String questionId,
      AnswerStatus answerStatus,
      @Nullable String answerRequestId,
      String argumentsJson) {}
}
