package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker.Answer;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.harness.local.LocalAnswerReceiptDTO.Status;

import java.util.Objects;
import java.util.UUID;

/** Answer state belongs to the request ledger; a question points to its most recent request. */
final class LocalAnswerJournal {
  private static final String ATTEMPTS = "answerAttempts";
  private static final String CURRENT = "answerRequestId";
  private final ObjectNode journal;

  LocalAnswerJournal(ObjectNode journal) {
    this.journal = journal;
  }

  JsonNode find(UUID id) {
    return journal.path(ATTEMPTS).path(id.toString());
  }

  int size() {
    return journal.path(ATTEMPTS).size();
  }

  JsonNode current() {
    return journal.path(ATTEMPTS).path(journal.path(CURRENT).asString());
  }

  static @Nullable Status status(JsonNode attempt) {
    return attempt.isMissingNode() ? null : Status.valueOf(attempt.required("status").asString());
  }

  LocalAnswerReceiptDTO receipt(UUID id) {
    var attempt = find(id);
    return new LocalAnswerReceiptDTO(
        id.toString(),
        attempt.required("questionId").asString(),
        Objects.requireNonNull(status(attempt)),
        attempt.path("resultCode").asString(null));
  }

  LocalAnswerReceiptDTO admit(UUID id, String question, String digest, String body) {
    var attempt = journal.withObjectProperty(ATTEMPTS).putObject(id.toString());
    attempt.put("questionId", question);
    // The native request ID can be reused; keep the platform target for exact CLI replay.
    var interactionId = journal.get("questionInteractionId");
    if (interactionId != null) {
      attempt.set("interactionId", interactionId);
    }
    attempt.put("digest", digest);
    attempt.set("answerJson", JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, body));
    attempt.put("status", Status.PENDING.name());
    journal.put(CURRENT, id.toString());
    return receipt(id);
  }

  @Nullable Answer delivery(boolean stopped) {
    var current = current();
    if (status(current) == Status.PENDING && !stopped) {
      return delivery(journal.required(CURRENT).asString(), current, false);
    }
    if (status(current) == Status.UNKNOWN) {
      return delivery(journal.required(CURRENT).asString(), current, true);
    }
    for (var entry : journal.path(ATTEMPTS).properties()) {
      if (status(entry.getValue()) == Status.UNKNOWN) {
        return delivery(entry.getKey(), entry.getValue(), true);
      }
    }
    return null;
  }

  private static Answer delivery(String id, JsonNode attempt, boolean offered) {
    return new Answer(
        UUID.fromString(id),
        attempt.required("questionId").asString(),
        serializeAnswer(attempt.required("answerJson")),
        offered);
  }

  private static String serializeAnswer(JsonNode answer) {
    try {
      return HarnessJson.STRICT_DECIMAL.writeValueAsString(HarnessJson.canonicalTree(answer));
    } catch (JacksonException error) {
      throw new IllegalStateException("Invalid stored Local answer JSON", error);
    }
  }

  boolean offer(Answer answer) {
    if (!current(answer) || status(current()) != Status.PENDING) {
      return false;
    }
    ((ObjectNode) current()).put("status", Status.UNKNOWN.name());
    return true;
  }

  boolean rejectPending(Answer answer, String code) {
    if (!current(answer) || status(current()) != Status.PENDING) {
      return false;
    }
    finish((ObjectNode) current(), Status.REJECTED, code);
    return true;
  }

  private boolean current(Answer answer) {
    return answer.requestId().toString().equals(journal.path(CURRENT).asString())
        && answer.questionId().equals(journal.path("question").path("requestId").asString());
  }

  void closeQuestion() {
    if (status(current()) == Status.PENDING) {
      finish((ObjectNode) current(), Status.REJECTED, "QUESTION_INACTIVE");
    }
    journal.remove(CURRENT);
    journal.remove("question");
  }

  boolean record(Answer answer, Snapshot reply) {
    var attempt = find(answer.requestId());
    if (status(attempt) != Status.UNKNOWN
        || !answer.questionId().equals(attempt.required("questionId").asString())) {
      return false;
    }
    String outcome = result(reply, answer.offered());
    if (outcome == null) {
      return false;
    }
    boolean accepted = "ANSWERED".equals(outcome) || "DECLINED".equals(outcome);
    finish((ObjectNode) attempt, accepted ? Status.ACCEPTED : Status.REJECTED, outcome);
    if (current(answer)
        && (accepted || !answer.questionId().equals(reply.question()) || !reply.live())) {
      closeQuestion();
    }
    return true;
  }

  private static void finish(ObjectNode attempt, Status status, String code) {
    attempt.put("status", status.name()).put("resultCode", code);
    attempt.remove("answerJson");
  }

  private static @Nullable String result(Snapshot reply, boolean receiptOnly) {
    if (!reply.error().isEmpty()) {
      return switch (reply.error()) {
        case "UNSUPPORTED_CAPABILITY", "INVALID_ANSWER" -> reply.error();
        case "CAPACITY", "STALE_QUESTION", "NOT_ACTIVE" -> receiptOnly ? null : reply.error();
        default -> null;
      };
    }
    if (reply.receipt().isEmpty()) {
      return null;
    }
    try {
      return switch (JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, reply.receipt())
          .path("kind")
          .asString()) {
        case "answered" -> "ANSWERED";
        case "declined" -> "DECLINED";
        case "rejected" -> "NATIVE_REJECTED";
        case "unsupported" -> "UNSUPPORTED_CAPABILITY";
        default -> null;
      };
    } catch (JacksonException malformed) {
      // A malformed receipt provides no proof of the outcome.
      return null;
    }
  }
}
