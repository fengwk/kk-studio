package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Durably records the user's answers and approval decisions for a native Local run. */
@Service
public class LocalInteractionService {
  private static final int MAX_ANSWER_BYTES = 16 * 1024;
  private static final int MAX_ANSWER_REQUESTS = 32;
  private static final int MAX_REASON_CHARS = 1024;
  private final HarnessRuntime runtime;
  private final HarnessStore store;
  private final HarnessTurnAuthorization authorization;
  private final TransactionTemplate transactions;

  public LocalInteractionService(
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

  public LocalAnswerReceiptDTO answer(
      StudioPrincipal actor,
      Long threadId,
      Long runId,
      UUID requestId,
      String questionId,
      JsonNode answer) {
    if (requestId == null || questionId == null || questionId.isBlank()) {
      throw DomainException.validation("questionId", "requestId and questionId are required");
    }
    String canonicalInput = canonicalAnswerJson(answer);
    return inRun(
        actor,
        threadId,
        runId,
        LocalInteractionService::questionInactive,
        run -> acceptAnswer(run, requestId, questionId, answer, canonicalInput));
  }

  /** For an authorized CLI turn; binds the platform interaction ID under the same run lock. */
  @Transactional(propagation = Propagation.MANDATORY)
  public LocalAnswerReceiptDTO answerInteraction(
      Long threadId,
      Long runId,
      Long launchEntryId,
      TurnIdentity identity,
      Long interactionId,
      UUID requestId,
      JsonNode answer) {
    String canonicalInput = canonicalAnswerJson(answer);
    String expected = interactionId.toString();
    return store.transaction(
        tx -> {
          var run =
              lockRun(
                  tx,
                  threadId,
                  runId,
                  new FrozenTurn(launchEntryId, identity),
                  LocalInteractionService::questionInactive);
          JsonNode prior = new LocalAnswerJournal(run.journal()).find(requestId);
          String questionId;
          if (!prior.isMissingNode()) {
            if (!expected.equals(prior.path("interactionId").asString(null))) {
              throw answerConflict();
            }
            questionId = prior.required("questionId").asString();
          } else {
            if (!expected.equals(run.journal().path("questionInteractionId").asString(null))) {
              throw questionInactive();
            }
            questionId = run.journal().path("question").path("requestId").asString();
          }
          return acceptAnswer(run, requestId, questionId, answer, canonicalInput);
        });
  }

  private static LocalAnswerReceiptDTO acceptAnswer(
      LockedRun run, UUID requestId, String questionId, JsonNode answer, String canonicalInput) {
    ObjectNode journal = run.journal();
    var answers = new LocalAnswerJournal(journal);
    String digest = answerDigest(questionId, canonicalInput);
    JsonNode priorAdmission = answers.find(requestId);
    if (!priorAdmission.isMissingNode()) {
      if (questionId.equals(priorAdmission.path("questionId").asString())
          && digest.equals(priorAdmission.path("digest").asString())) {
        return answers.receipt(requestId);
      }
      throw answerConflict();
    }
    run.requireActive();
    JsonNode question = journal.path("question");
    if (!isQuestionFrame(question) || !questionId.equals(question.path("requestId").asString(""))) {
      throw questionInactive();
    }
    String canonicalAnswer = validateAndCanonicalize(question.path("question"), answer);
    if (!canonicalInput.equals(canonicalAnswer)) {
      throw new IllegalStateException("Local answer canonicalization changed");
    }
    var currentStatus = LocalAnswerJournal.status(answers.current());
    if (currentStatus != null && currentStatus != LocalAnswerReceiptDTO.Status.REJECTED) {
      throw answerConflict();
    }
    if (answers.size() >= MAX_ANSWER_REQUESTS) {
      throw DomainException.conflict(
          "LOCAL_ANSWER_REQUEST_LIMIT", "The Local turn has too many answer requests");
    }
    var receipt = answers.admit(requestId, questionId, digest, canonicalAnswer);
    run.saveAndWake();
    return receipt;
  }

  /**
   * Records one decision for a waiting native approval. Repeating the same decision is accepted;
   * once the native program closes the request it is reported as no longer active.
   */
  public void decide(
      StudioPrincipal actor,
      Long threadId,
      Long runId,
      String approvalId,
      UUID decisionId,
      boolean allow,
      @Nullable String reason) {
    if (decisionId == null) {
      throw DomainException.validation("decisionId", "decisionId is required");
    }
    String denial = allow || reason == null || reason.isBlank() ? null : reason;
    if (denial != null && (denial.length() > MAX_REASON_CHARS || denial.indexOf('\0') >= 0)) {
      throw DomainException.validation(
          "reason", "reason must be at most " + MAX_REASON_CHARS + " characters without NUL");
    }
    inRun(
        actor,
        threadId,
        runId,
        LocalInteractionService::approvalInactive,
        run -> {
          ObjectNode entry = new LocalApprovalJournal(run.journal()).find(approvalId);
          if (entry == null) {
            throw approvalInactive();
          }
          recordDecision(run, entry, decisionId, allow, denial);
          return null;
        });
  }

  /**
   * For an authorized CLI turn; a recycled native approval ID cannot match an older interaction.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void decideInteraction(
      Long threadId,
      Long runId,
      Long launchEntryId,
      TurnIdentity identity,
      Long interactionId,
      UUID decisionId,
      boolean allow) {
    store.transaction(
        tx -> {
          var run =
              lockRun(
                  tx,
                  threadId,
                  runId,
                  new FrozenTurn(launchEntryId, identity),
                  LocalInteractionService::approvalInactive);
          var entry = new LocalApprovalJournal(run.journal()).findInteraction(interactionId);
          if (entry == null) {
            throw approvalInactive();
          }
          recordDecision(run, entry, decisionId, allow, null);
          return null;
        });
  }

  private static void recordDecision(
      LockedRun run, ObjectNode entry, UUID decisionId, boolean allow, @Nullable String denial) {
    JsonNode prior = LocalApprovalJournal.decision(entry);
    if (prior != null) {
      if (decisionId.toString().equals(prior.path("id").asString(null))
          && allow == prior.path("allow").asBoolean()) {
        return;
      }
      throw DomainException.conflict(
          "LOCAL_APPROVAL_ALREADY_DECIDED", "The Local approval already has a decision");
    }
    run.requireActive();
    LocalApprovalJournal.decide(entry, decisionId, allow, denial);
    run.saveAndWake();
  }

  /** Runs one interaction of the run's frozen actor under the authorization, tree and run locks. */
  private <T> T inRun(
      StudioPrincipal actor,
      Long threadId,
      Long runId,
      Supplier<DomainException> inactive,
      Function<LockedRun, T> interaction) {
    FrozenTurn frozen = frozenTurn(threadId, runId, inactive);
    TurnIdentity identity = frozen.identity();
    Long rootId =
        runtime.findRootThreadId(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    return transactions.execute(
        status -> {
          authorization.lockActive(actor.userId(), rootId, identity);
          return store.transaction(
              tx -> interaction.apply(lockRun(tx, threadId, runId, frozen, inactive)));
        });
  }

  private LockedRun lockRun(
      HarnessStore.Transaction tx,
      Long threadId,
      Long runId,
      FrozenTurn frozen,
      Supplier<DomainException> inactive) {
    ThreadTreeLocks.lockForThread(tx, threadId);
    var thread = tx.threads().lock(threadId).orElseThrow(() -> DomainException.notFound("thread"));
    var turns = tx.driverStorage("local", LocalExecutionStore.class);
    var turn = turns.lock(runId).orElseThrow(inactive);
    if (!turn.threadId().equals(threadId)
        || !turn.sessionId().equals(thread.sessionId())
        || !turn.launchEntryId().equals(frozen.launchEntryId())) {
      throw inactive.get();
    }
    Entry anchor = tx.entries().find(turn.launchEntryId()).orElseThrow(inactive);
    if (!anchor.sessionId().equals(thread.sessionId())
        || !(anchor.payload() instanceof HistoryStartPayload start)
        || !start.ownerThreadId().equals(threadId)
        || !frozen.identity().equals(start.identity())) {
      throw inactive.get();
    }
    return new LockedRun(
        tx, turns, turn, thread, frozen.identity(), journal(turn.journal()), inactive);
  }

  private final class LockedRun {
    private final HarnessStore.Transaction tx;
    private final LocalExecutionStore turns;
    private final LocalExecutionStore.Execution turn;
    private final ThreadState thread;
    private final TurnIdentity identity;
    private final ObjectNode journal;
    private final Supplier<DomainException> inactive;

    private LockedRun(
        HarnessStore.Transaction tx,
        LocalExecutionStore turns,
        LocalExecutionStore.Execution turn,
        ThreadState thread,
        TurnIdentity identity,
        ObjectNode journal,
        Supplier<DomainException> inactive) {
      this.tx = tx;
      this.turns = turns;
      this.turn = turn;
      this.thread = thread;
      this.identity = identity;
      this.journal = journal;
      this.inactive = inactive;
    }

    private ObjectNode journal() {
      return journal;
    }

    private void requireActive() {
      if (turn.terminalEntryId() != null
          || turn.environmentId() == null
          || thread.executionControl().isStopped()
          || journal.path("stop").asBoolean()
          || !identity.equals(runtime.findActiveThreadTurn(tx, thread).orElse(null))) {
        throw inactive.get();
      }
    }

    private void saveAndWake() {
      turns.journal(turn.id(), write(journal));
      tx.work()
          .request(
              new WorkTarget(LocalTurnWorker.TYPE, turn.id()),
              EnvironmentId.of(turn.environmentId()));
    }
  }

  private FrozenTurn frozenTurn(Long threadId, Long runId, Supplier<DomainException> inactive) {
    return store.readSnapshot(
        tx -> {
          var turn =
              tx.driverStorage("local", LocalExecutionStore.class)
                  .find(runId)
                  .filter(candidate -> candidate.threadId().equals(threadId))
                  .orElseThrow(inactive);
          var thread =
              tx.threads().find(threadId).orElseThrow(() -> DomainException.notFound("thread"));
          if (!turn.sessionId().equals(thread.sessionId())) {
            throw inactive.get();
          }
          Long rootId = thread.rootThreadId();
          // A subagent has its own session. Validate the execution root, not session equality with
          // it.
          if (!rootId.equals(threadId)) {
            tx.threads()
                .find(rootId)
                .filter(root -> rootId.equals(root.rootThreadId()))
                .orElseThrow(inactive);
          }
          Long launchEntryId = turn.launchEntryId();
          if (!tx.entries().isAncestor(thread.headEntryId(), launchEntryId)) {
            throw inactive.get();
          }
          Entry startEntry = tx.entries().find(launchEntryId).orElseThrow(inactive);
          if (!startEntry.sessionId().equals(thread.sessionId())
              || !(startEntry.payload() instanceof HistoryStartPayload start)
              || !start.ownerThreadId().equals(threadId)
              || start.identity() == null) {
            throw inactive.get();
          }
          return new FrozenTurn(launchEntryId, start.identity());
        });
  }

  private static String canonicalAnswerJson(JsonNode answer) {
    if (answer == null || !answer.isObject()) {
      throw DomainException.validation("answer", "answer must be a JSON object");
    }
    String canonical = write(HarnessJson.canonicalTree(answer));
    if (canonical.getBytes(StandardCharsets.UTF_8).length > MAX_ANSWER_BYTES) {
      throw DomainException.validation("answer", "answer exceeds 16 KiB");
    }
    return canonical;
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
        "LOCAL_QUESTION_ALREADY_ANSWERED",
        "The Local question already has a conflicting answer request");
  }

  private static boolean isQuestionFrame(JsonNode frame) {
    return frame != null
        && frame.isObject()
        && "question".equals(frame.path("type").asString())
        && !frame.path("requestId").asString().isBlank()
        && frame.path("question").isObject()
        && frame.path("question").path("questions").isArray();
  }

  private static ObjectNode journal(String journalJson) {
    try {
      return (ObjectNode) JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, journalJson);
    } catch (JacksonException error) {
      throw new IllegalStateException("Invalid Local turn journal", error);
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
      var items = new HashMap<String, JsonNode>();
      for (JsonNode item : question.path("questions")) {
        if (items.putIfAbsent(item.path("id").asString(), item) != null) {
          throw DomainException.validation("question.questions", "Duplicate question id");
        }
      }
      JsonNode values = answer.get("answers");
      if (values == null || !values.isObject() || values.isEmpty()) {
        throw DomainException.validation("answer.answers", "answered requires answer values");
      }
      for (var entry : values.properties()) {
        JsonNode item = items.get(entry.getKey());
        if (item != null && item.path("secret").asBoolean()) {
          throw DomainException.validation("answer.answers", "Secret answers cannot be journaled");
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
        if (item == null || !validValue) {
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

  private static DomainException approvalInactive() {
    return DomainException.conflict(
        "LOCAL_APPROVAL_NOT_ACTIVE", "No matching Local approval is waiting");
  }

  private static DomainException questionInactive() {
    return DomainException.conflict(
        "LOCAL_QUESTION_NOT_ACTIVE", "No matching Local question is active");
  }

  private record FrozenTurn(Long launchEntryId, TurnIdentity identity) {}
}
