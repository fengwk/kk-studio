package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Reads and durably answers a native Local turn question. */
@Service
public class LocalQuestionService {
  private static final int MAX_ANSWER_BYTES = 16 * 1024;
  private final HarnessRuntime runtime;
  private final HarnessStore store;
  private final HarnessTurnAuthorization authorization;
  private final TransactionTemplate transactions;

  public LocalQuestionService(
      HarnessRuntime runtime,
      HarnessStore store,
      HarnessTurnAuthorization authorization,
      PlatformTransactionManager transactionManager) {
    this.runtime = runtime;
    this.store = store;
    this.authorization = authorization;
    this.transactions = new TransactionTemplate(transactionManager);
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public JsonNode get(StudioPrincipal actor, UUID threadId, UUID turnId) {
    TurnIdentity identity = activeIdentity(threadId, turnId);
    UUID rootId =
        runtime.findRootThreadId(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    return Objects.requireNonNull(
        transactions.execute(
            status ->
                store.transaction(
                    tx -> {
                      authorization.lockActive(actor.userId(), rootId, identity);
                      tx.threads()
                          .lock(threadId)
                          .orElseThrow(() -> DomainException.notFound("thread"));
                      LocalTurnStore turns = tx.driverStorage("local", LocalTurnStore.class);
                      LocalTurnStore.Turn turn = turns.lock(turnId).orElseThrow(() -> inactive());
                      requireOpen(turn, threadId);
                      JsonNode question = journal(turn.frozenPlan()).path("question");
                      if (!isQuestionFrame(question)) {
                        throw inactive();
                      }
                      return question.deepCopy();
                    })));
  }

  public void answer(
      StudioPrincipal actor,
      UUID threadId,
      UUID turnId,
      UUID requestId,
      String questionId,
      JsonNode answer) {
    if (requestId == null || questionId == null || questionId.isBlank()) {
      throw DomainException.validation("questionId", "requestId and questionId are required");
    }
    FrozenTurn frozen = frozenTurn(threadId, turnId);
    TurnIdentity identity = frozen.identity();
    UUID rootId =
        runtime.findRootThreadId(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    String canonicalInput = canonicalAnswerJson(answer);
    String digest = answerDigest(questionId, canonicalInput);
    transactions.execute(
        status ->
            store.transaction(
                tx -> {
                  authorization.lockActive(actor.userId(), rootId, identity);
                  ThreadTreeLocks.lockForThread(tx, threadId);
                  ThreadState thread =
                      tx.threads()
                          .lock(threadId)
                          .orElseThrow(() -> DomainException.notFound("thread"));
                  LocalTurnStore turns = tx.driverStorage("local", LocalTurnStore.class);
                  LocalTurnStore.Turn turn = turns.lock(turnId).orElseThrow(() -> inactive());
                  if (!turn.threadId().equals(threadId)
                      || !turn.startEntryId().equals(frozen.startEntryId())) {
                    throw inactive();
                  }
                  verifyFrozenIdentity(
                      tx.entries().find(turn.startEntryId()).orElse(null), identity);

                  ObjectNode journal = journal(turn.frozenPlan());
                  ObjectNode accepted = acceptedAnswers(journal);
                  JsonNode priorAdmission = accepted.get(requestId.toString());
                  if (priorAdmission != null) {
                    if (questionId.equals(priorAdmission.path("questionId").asString())
                        && digest.equals(priorAdmission.path("digest").asString())) {
                      return null;
                    }
                    throw answerConflict();
                  }

                  if (turn.endEntryId() != null || turn.environmentId() == null) {
                    throw inactive();
                  }
                  TurnIdentity active =
                      TurnIdentity.active(
                          thread,
                          tx.entries().loadCurrent(thread.headEntryId()),
                          tx.commands().listQueued(threadId));
                  if (!identity.equals(active)) {
                    throw inactive();
                  }

                  JsonNode question = journal.path("question");
                  if (!isQuestionFrame(question)
                      || !questionId.equals(question.path("requestId").asString(""))) {
                    throw inactive();
                  }
                  String canonicalAnswer =
                      validateAndCanonicalize(question.path("question"), answer);
                  if (!canonicalInput.equals(canonicalAnswer)) {
                    throw new IllegalStateException("Local answer canonicalization changed");
                  }
                  for (JsonNode admission : accepted) {
                    if (questionId.equals(admission.path("questionId").asString())) {
                      throw answerConflict();
                    }
                  }
                  if (accepted.size() >= MAX_ANSWER_REQUESTS) {
                    throw DomainException.conflict(
                        "LOCAL_ANSWER_REQUEST_LIMIT",
                        "The Local turn has too many accepted answers");
                  }

                  clearPriorAnswerForNewQuestion(journal, accepted, questionId);
                  ObjectNode admission = HarnessJson.STRICT_DECIMAL.createObjectNode();
                  admission.put("questionId", questionId);
                  admission.put("digest", digest);
                  accepted.set(requestId.toString(), admission);
                  ObjectNode pendingAnswer = HarnessJson.STRICT_DECIMAL.createObjectNode();
                  pendingAnswer.put("requestId", requestId.toString());
                  pendingAnswer.put("questionId", questionId);
                  pendingAnswer.put("answerJson", canonicalAnswer);
                  journal.set("answer", pendingAnswer);
                  turns.journal(turnId, write(journal));
                  tx.work()
                      .request(
                          new WorkTarget(LocalTurnWorker.TYPE, turnId),
                          EnvironmentId.of(turn.environmentId()));
                  return null;
                }));
  }

  private TurnIdentity activeIdentity(UUID threadId, UUID turnId) {
    return runtime
        .findActiveThreadTurn(threadId)
        .filter(identity -> identity.turnId().equals(turnId))
        .orElseThrow(() -> inactive());
  }

  private FrozenTurn frozenTurn(UUID threadId, UUID turnId) {
    LocalTurnStore.Turn turn =
        store.readSnapshot(
            tx ->
                tx.driverStorage("local", LocalTurnStore.class)
                    .find(turnId)
                    .filter(candidate -> candidate.threadId().equals(threadId))
                    .orElseThrow(() -> inactive()));
    Entry startEntry =
        runtime.getThreadHistory(threadId).path().entries().stream()
            .filter(entry -> entry.id().equals(turn.startEntryId()))
            .findFirst()
            .orElseThrow(() -> inactive());
    if (!(startEntry.payload() instanceof TurnStartPayload start)
        || !start.ownerThreadId().equals(threadId)
        || start.identity() == null
        || !turnId.equals(start.identity().turnId())) {
      throw inactive();
    }
    return new FrozenTurn(turn.startEntryId(), start.identity());
  }

  private static void verifyFrozenIdentity(Entry entry, TurnIdentity expected) {
    if (entry == null
        || !(entry.payload() instanceof TurnStartPayload start)
        || !expected.equals(start.identity())) {
      throw inactive();
    }
  }

  private static ObjectNode acceptedAnswers(ObjectNode journal) {
    JsonNode value = journal.get("answersByRequestId");
    if (value == null) {
      ObjectNode accepted = HarnessJson.STRICT_DECIMAL.createObjectNode();
      journal.set("answersByRequestId", accepted);
      return accepted;
    }
    if (!(value instanceof ObjectNode accepted)) {
      throw new IllegalStateException("Invalid Local answer admission journal");
    }
    return accepted;
  }

  private static void clearPriorAnswerForNewQuestion(
      ObjectNode journal, ObjectNode accepted, String questionId) {
    JsonNode pending = journal.get("answer");
    if (pending != null && !pending.isNull()) {
      if (!pending.isObject()) {
        throw new IllegalStateException("Invalid pending Local answer");
      }
      String priorQuestionId = pending.path("questionId").asString("");
      if (priorQuestionId.isBlank()) {
        throw new IllegalStateException("Pending Local answer has no question identity");
      }
      if (questionId.equals(priorQuestionId)) {
        throw answerConflict();
      }
      // The current question is authoritative and differs from the question for this pending
      // answer.
      journal.remove("answer");
      journal.remove("answerReceipt");
      return;
    }
    if (journal.has("answerReceipt")) {
      boolean hasEarlierQuestion = false;
      for (JsonNode admission : accepted) {
        if (!questionId.equals(admission.path("questionId").asString())) {
          hasEarlierQuestion = true;
          break;
        }
      }
      if (hasEarlierQuestion) {
        journal.remove("answerReceipt");
      }
    }
  }

  private static String canonicalAnswerJson(JsonNode answer) {
    if (answer == null || !answer.isObject()) {
      throw DomainException.validation("answer", "answer must be a JSON object");
    }
    String canonical = write(canonicalize(answer));
    if (canonical.getBytes(StandardCharsets.UTF_8).length > MAX_ANSWER_BYTES) {
      throw DomainException.validation("answer", "answer exceeds 16 KiB");
    }
    return canonical;
  }

  private static JsonNode canonicalize(JsonNode value) {
    if (value.isObject()) {
      ObjectNode canonical = HarnessJson.STRICT_DECIMAL.createObjectNode();
      ArrayList<String> names = new ArrayList<>();
      value.propertyNames().forEach(names::add);
      names.sort(String::compareTo);
      for (String name : names) {
        canonical.set(name, canonicalize(value.get(name)));
      }
      return canonical;
    }
    if (value.isArray()) {
      ArrayNode canonical = HarnessJson.STRICT_DECIMAL.createArrayNode();
      for (JsonNode item : value) {
        canonical.add(canonicalize(item));
      }
      return canonical;
    }
    return value.deepCopy();
  }

  static String answerDigest(String questionId, String canonicalAnswer) {
    try {
      String framed = questionId.length() + ":" + questionId + canonicalAnswer;
      byte[] bytes =
          MessageDigest.getInstance("SHA-256").digest(framed.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(bytes);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is not available", impossible);
    }
  }

  private static DomainException answerConflict() {
    return DomainException.conflict(
        "LOCAL_QUESTION_ALREADY_ANSWERED", "The Local question already has an accepted answer");
  }

  private static void requireOpen(LocalTurnStore.Turn turn, UUID threadId) {
    if (!turn.threadId().equals(threadId)
        || turn.endEntryId() != null
        || turn.environmentId() == null) {
      throw inactive();
    }
  }

  private static boolean isQuestionFrame(JsonNode frame) {
    return frame != null
        && frame.isObject()
        && "question".equals(frame.path("type").asString())
        && !frame.path("requestId").asString().isBlank()
        && frame.path("question").isObject()
        && frame.path("question").path("questions").isArray();
  }

  private static ObjectNode journal(String frozenPlan) {
    try {
      JsonNode root = HarnessJson.STRICT_DECIMAL.readTree(frozenPlan);
      JsonNode journal = root == null ? null : root.path("journal");
      return journal != null && journal.isObject()
          ? (ObjectNode) journal.deepCopy()
          : HarnessJson.STRICT_DECIMAL.createObjectNode();
    } catch (JacksonException error) {
      throw new IllegalStateException("Invalid frozen Local turn journal", error);
    }
  }

  static String validateAndCanonicalize(JsonNode question, JsonNode answer) {
    if (answer == null || !answer.isObject()) {
      throw DomainException.validation("answer", "answer must be a JSON object");
    }
    String kind = answer.path("kind").asString("");
    if (!"answered".equals(kind) && !"declined".equals(kind)) {
      throw DomainException.validation("answer.kind", "kind must be answered or declined");
    }
    if ("declined".equals(kind)) {
      if (answer.size() != 1) {
        throw DomainException.validation("answer", "declined answer must not include values");
      }
    } else {
      JsonNode values = answer.get("answers");
      if (values == null || !values.isObject() || values.isEmpty()) {
        throw DomainException.validation("answer.answers", "answered requires answer values");
      }
      for (var entry : values.properties()) {
        boolean known = false;
        for (JsonNode item : question.path("questions")) {
          if (entry.getKey().equals(item.path("id").asString())) {
            if (item.path("secret").asBoolean()) {
              throw DomainException.validation(
                  "answer.answers", "Secret answers cannot be journaled");
            }
            known = true;
            break;
          }
        }
        JsonNode value = entry.getValue();
        boolean validValue =
            value != null
                && value.isObject()
                && !value.isEmpty()
                && value.properties().stream()
                    .allMatch(
                        field ->
                            switch (field.getKey()) {
                              case "text" -> field.getValue().isString();
                              case "selected" -> field.getValue().isArray()
                                  && allStrings(field.getValue());
                              default -> false;
                            });
        if (!known || !validValue) {
          throw DomainException.validation(
              "answer.answers", "answer values must match known question items");
        }
      }
    }
    return canonicalAnswerJson(answer);
  }

  private static boolean allStrings(JsonNode values) {
    for (JsonNode value : values) {
      if (!value.isString()) {
        return false;
      }
    }
    return true;
  }

  private static String write(JsonNode value) {
    try {
      return HarnessJson.STRICT_DECIMAL.writeValueAsString(value);
    } catch (JacksonException error) {
      throw DomainException.validation("answer", "answer must contain valid JSON");
    }
  }

  private static DomainException inactive() {
    return DomainException.conflict(
        "LOCAL_QUESTION_NOT_ACTIVE", "No matching Local question is active");
  }

  private record FrozenTurn(UUID startEntryId, TurnIdentity identity) {}

  private static final int MAX_ANSWER_REQUESTS = 32;
}
