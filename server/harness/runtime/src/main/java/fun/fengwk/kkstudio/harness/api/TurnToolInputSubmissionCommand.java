package fun.fengwk.kkstudio.harness.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * An immutable answer scoped to the single trusted numeric actorId and turn; {@code questionId} is
 * the tool invocation ID. A declined submission must not carry answers. Questionnaire coverage is
 * only checked by the runtime against the frozen questionnaire; null inner lists are preserved for
 * unanswered questions. Retries with the same {@code submissionId} and {@code actorId} must carry
 * the same answers.
 */
public record TurnToolInputSubmissionCommand(
    Long threadId,
    Long actorId,
    Long controlId,
    Long questionId,
    UUID submissionId,
    boolean declined,
    List<List<String>> answers) {

  public TurnToolInputSubmissionCommand {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (actorId != null && actorId <= 0) {
      throw new IllegalArgumentException("actorId must be positive");
    }
    if (controlId != null && controlId <= 0) {
      throw new IllegalArgumentException("controlId must be positive");
    }
    if (questionId != null && questionId <= 0) {
      throw new IllegalArgumentException("questionId must be positive");
    }
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    Objects.requireNonNull(questionId, "questionId");
    Objects.requireNonNull(submissionId, "submissionId");
    Objects.requireNonNull(answers, "answers");
    List<List<String>> copied = new ArrayList<>(answers.size());
    for (List<String> questionAnswers : answers) {
      // null 表示该问题未填写，交由 runtime 按冻结问卷精确拒绝，不能用 List.copyOf 抹平。
      copied.add(questionAnswers == null ? null : List.copyOf(questionAnswers));
    }
    answers = Collections.unmodifiableList(copied);
    if (declined && !answers.isEmpty()) {
      throw new IllegalArgumentException("a declined submission must not carry answers");
    }
  }
}
