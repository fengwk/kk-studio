package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;

import java.util.Objects;
import java.util.UUID;

/** Takes all product locks before the Harness admission and attachment transaction. */
@Service
public class HarnessTurnSubmissionService {
  private final HarnessRuntime runtime;
  private final HarnessTurnAuthorization authorization;
  private final SessionInitialSettings settings;
  private final HarnessCommandAcceptanceOrchestrator acceptance;
  private final ModelImageCountLimitResolver imageLimits;
  private final TransactionTemplate writes;

  public HarnessTurnSubmissionService(
      HarnessRuntime runtime,
      HarnessTurnAuthorization authorization,
      SessionInitialSettings settings,
      HarnessCommandAcceptanceOrchestrator acceptance,
      ModelImageCountLimitResolver imageLimits,
      PlatformTransactionManager transactions) {
    this.runtime = runtime;
    this.authorization = authorization;
    this.settings = settings;
    this.acceptance = acceptance;
    this.imageLimits = imageLimits;
    this.writes = new TransactionTemplate(transactions);
    this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public TurnReceipt submit(UUID actorId, HarnessRuntimeRequestMapper.TurnSubmission input) {
    if (input.turnId() != null) {
      var append =
          new TurnCommand.Append(
              input.threadId(), actorId, input.key(), input.turnId(), input.message());
      var target =
          runtime
              .findActiveTurn(input.threadId())
              .filter(turn -> turn.turnId().equals(input.turnId()))
              .or(() -> runtime.findAcceptedAppendAuthorization(append))
              .orElseThrow(
                  () -> DomainException.conflict("TURN_TARGET_INACTIVE", "Turn is not active"));
      return Objects.requireNonNull(
          writes.execute(
              status -> {
                authorization.lockActive(actorId, input.threadId(), target);
                return acceptance.submitTurn(append, imageLimits.resolve(target));
              }));
    }
    return Objects.requireNonNull(
        writes.execute(
            status -> {
              var grant = authorization.lockStart(actorId, input.threadId(), input.agentId());
              if (input.modelOverride() != null && !grant.agentOwnerId().equals(actorId)) {
                throw DomainException.validation(
                    "modelOverride", "A shared Agent cannot be overridden");
              }
              var snapshot =
                  settings.resolve(input.agentId(), grant.agentOwnerId(), input.modelOverride());
              return acceptance.submitTurn(
                  new TurnCommand.Start(
                      input.threadId(),
                      actorId,
                      input.key(),
                      input.expectedHeadEntryId(),
                      input.agentId(),
                      input.modelOverride(),
                      input.message(),
                      snapshot,
                      grant.placement(),
                      grant.authorizationSource()),
                  imageLimits.resolve(snapshot));
            }));
  }
}
