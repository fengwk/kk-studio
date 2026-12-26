package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.harness.api.entry.CanonicalNames;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * An immutable answer scoped to the actor and turn; {@code questionId} is the tool invocation UUID.
 * Actor is canonicalized, and a declined submission must not carry answers. Questionnaire coverage
 * is only checked by the runtime against the frozen questionnaire; null inner lists are preserved
 * for unanswered questions. Retries with the same {@code submissionId} must carry the same answers.
 */
public record TurnToolInputSubmissionCommand(
    UUID threadId,
    UUID actorId,
    UUID turnId,
    UUID questionId,
    UUID submissionId,
    String actor,
    boolean declined,
    List<List<String>> answers) {

  public TurnToolInputSubmissionCommand {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(questionId, "questionId");
    Objects.requireNonNull(submissionId, "submissionId");
    actor = CanonicalNames.requireName(actor, "actor");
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
