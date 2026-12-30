package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.*;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalHistoryWriter;
import fun.fengwk.kkstudio.harness.local.LocalStepAction;
import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProjector;
import fun.fengwk.kkstudio.harness.local.LocalStepProtocol;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.ActiveExecutionQuery;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Real PG liveness and execution routing; the operation exposes its authorized context. */
class LocalExecutionOperationsPostgresTest {
  @Test
  void resolvesRunAndTurnSeparatelyWhileRunningAndWaitingAndRejectsInvalidSources() {
    for (boolean waiting : List.of(false, true)) {
      var store = resetStore();
      var environment = EnvironmentId.of(nextId());
      seedEnvironment(environment.value());
      Long run = nextId();
      Long turn = nextId();
      var seed = seedLocalTurn(store, environment, run, "{}", turn);
      assertNotEquals(run, turn);
      var drivers = new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class)));
      store.transaction(
          tx -> {
            tx.threads().lock(seed.threadId()).orElseThrow();
            privateStore(tx).lock(run).orElseThrow();
            ExecutionExitLedger.register(
                tx,
                run,
                seed.threadId(),
                run,
                1,
                UUID.randomUUID(),
                ExecutionExitKind.LOCAL_EXECUTION,
                null,
                environment,
                seed.start());
            var projector = new LocalStepProjector("claude");
            var checkpoint = LocalStepCheckpoint.initial();
            var actions = new ArrayList<LocalStepAction>();
            var frames = new ArrayList<String>();
            frames.add(
                "{\"type\":\"session\",\"streamEpoch\":\"e\",\"seq\":1,\"nativeSessionId\":\"native\",\"capabilities\":{\"answer\":true,\"approve\":false,\"steer\":true,\"stopJob\":false}}");
            frames.add(
                "{\"type\":\"text\",\"streamEpoch\":\"e\",\"seq\":2,\"step\":1,\"text\":\"preview\"}");
            if (waiting) {
              frames.add(
                  "{\"type\":\"step\",\"streamEpoch\":\"e\",\"seq\":3,\"step\":1,\"continues\":false}");
              frames.add("{\"type\":\"waiting\",\"streamEpoch\":\"e\",\"seq\":4,\"jobs\":0}");
            }
            for (String frame : frames) {
              var projection = projector.apply(checkpoint, LocalStepProtocol.decode(frame));
              checkpoint = projection.checkpoint();
              actions.addAll(projection.actions());
            }
            var data = HarnessJson.STRICT_DECIMAL.createObjectNode();
            new LocalHistoryWriter()
                .write(
                    tx,
                    privateStore(tx).find(run).orElseThrow(),
                    tx.threads().find(seed.threadId()).orElseThrow(),
                    actions,
                    ignored -> {
                      throw new AssertionError();
                    },
                    null,
                    null,
                    data);
            checkpoint.writeTo(data);
            privateStore(tx).journal(run, data.toString());
            setNativeSessionId(tx, run, "native");
            return null;
          });
      var operations =
          new ExecutionOperations(
              ExecutionTestRequests.grants("READ"),
              id ->
                  store.readSnapshot(
                      tx -> {
                        if (Boolean.TRUE.equals(
                            jdbc()
                                .queryForObject(
                                    "select disabled_at is not null from user_account where id=?",
                                    Boolean.class,
                                    seed.actor()))) {
                          return Optional.empty();
                        }
                        return ActiveExecutionQuery.find(tx, id, drivers)
                            .map(
                                active ->
                                    new ExecutionLookup.Execution(
                                        active.turn().controlId(),
                                        active.turn().actorId(),
                                        active.sessionId(),
                                        active.sessionId(),
                                        active.rootThreadId(),
                                        nextId(),
                                        environment.value(),
                                        "/fixture",
                                        active.turn().agent().agentId()));
                      }),
              List.of(
                  new ExecutionOperations.Operation() {
                    public String name() {
                      return "space.show";
                    }

                    public ExecutionResult execute(ExecutionRequest request) {
                      return ExecutionOperations.success(
                          HarnessJson.STRICT_DECIMAL,
                          Map.of("controlId", request.execution().controlId().toString()));
                    }
                  }));
      var call =
          ExecutionCall.newBuilder()
              .setOperation("space.show")
              .setExecution(
                  ExecutionIdentity.newBuilder()
                      .setExecutionId(run)
                      .setControlId(turn)
                      .setCwd("/fixture"))
              .build();
      assertEquals(
          turn.toString(),
          HarnessJson.STRICT_DECIMAL
              .readTree(operations.handle(environment, call).getResultJson())
              .path("controlId")
              .asString());
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          operations
              .handle(
                  environment,
                  call.toBuilder()
                      .setExecution(call.getExecution().toBuilder().setControlId(nextId()))
                      .build())
              .getErrorCode());
      jdbc()
          .update("update user_account set disabled_at=current_timestamp where id=?", seed.actor());
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          operations.handle(environment, call).getErrorCode());
      jdbc().update("update user_account set disabled_at=null where id=?", seed.actor());
      store.transaction(
          tx -> {
            tx.threads().lock(seed.threadId()).orElseThrow();
            privateStore(tx).lock(run).orElseThrow();
            privateStore(tx).journal(run, "{\"stop\":true}");
            return null;
          });
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          operations.handle(environment, call).getErrorCode());
      store.transaction(
          tx -> {
            tx.threads().lock(seed.threadId()).orElseThrow();
            privateStore(tx).lock(run).orElseThrow();
            privateStore(tx).journal(run, "{}");
            var thread = tx.threads().find(seed.threadId()).orElseThrow();
            var projector = new LocalStepProjector("claude");
            var data = HarnessJson.STRICT_DECIMAL.createObjectNode();
            new LocalHistoryWriter()
                .write(
                    tx,
                    privateStore(tx).find(run).orElseThrow(),
                    thread,
                    projector
                        .terminate(
                            LocalStepCheckpoint.initial(),
                            new LocalStepFrame.Outcome("completed", null, null))
                        .actions(),
                    ignored -> {
                      throw new AssertionError();
                    },
                    null,
                    null,
                    data);
            return null;
          });
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN,
          operations.handle(environment, call).getErrorCode());
    }
  }
}
