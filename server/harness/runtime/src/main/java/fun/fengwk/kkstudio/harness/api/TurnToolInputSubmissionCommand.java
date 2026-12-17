package fun.fengwk.kkstudio.harness.api;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** An answer scoped to the actor and turn; {@code questionId} is the Builtin invocation UUID. */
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
    Objects.requireNonNull(answers, "answers");
  }

  public ToolInputSubmissionCommand submission() {
    return new ToolInputSubmissionCommand(
        threadId, questionId, submissionId, actor, declined, answers);
  }
}
