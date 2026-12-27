package fun.fengwk.kkstudio.harness.builtin.port;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ModelGateway 的执行键与取值校验。 */
class ModelGatewayTest {

  private static final TurnIdentity TURN_IDENTITY =
      new TurnIdentity(
          id(1L),
          id(2L),
          id(3L),
          new TurnIdentity.AgentRef(id(4L), id(5L), "builtin"),
          null,
          List.of(),
          new UUID(0L, 9L),
          0L);

  @Test
  void executionFreezesTheKeyAndTheRequest() {
    ModelGateway.Execution execution =
        new ModelGateway.Execution(
            id(42L), 3, ProviderType.OPENAI, PortTestData.providerRequest(), TURN_IDENTITY);
    assertEquals(id(42L), execution.invocationId());
    assertEquals(3, execution.proposedAttempt());
    assertEquals(ProviderType.OPENAI, execution.providerType());
    assertEquals(PortTestData.providerRequest(), execution.request());
    assertEquals(TURN_IDENTITY, execution.turnIdentity());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ModelGateway.Execution(
                id(1L), 0, ProviderType.OPENAI, PortTestData.providerRequest(), TURN_IDENTITY));
    assertThrows(
        NullPointerException.class,
        () -> new ModelGateway.Execution(id(1L), 1, ProviderType.OPENAI, null, TURN_IDENTITY));
    assertThrows(
        NullPointerException.class,
        () ->
            new ModelGateway.Execution(
                id(1L), 1, null, PortTestData.providerRequest(), TURN_IDENTITY));
    assertThrows(
        NullPointerException.class,
        () ->
            new ModelGateway.Execution(
                id(1L), 1, ProviderType.OPENAI, PortTestData.providerRequest(), null));
  }

  @Test
  void busyRejectedAndOutcomesValidateTheirFacts() {
    ModelInvocationError error = new ModelInvocationError(ProviderErrorKind.TRANSIENT, "busy");
    assertThrows(NullPointerException.class, () -> new ModelGateway.Busy(null));
    assertThrows(IllegalArgumentException.class, () -> new ModelGateway.Busy(Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class, () -> new ModelGateway.Busy(Duration.ofNanos(1_500_000)));
    assertEquals(Duration.ofSeconds(5), new ModelGateway.Busy(Duration.ofSeconds(5)).retryAfter());
    assertThrows(NullPointerException.class, () -> new ModelGateway.Rejected(null));
    assertEquals(error, new ModelGateway.Rejected(error).error());
    assertThrows(NullPointerException.class, () -> new ModelGateway.Succeeded(null));
    assertThrows(NullPointerException.class, () -> new ModelGateway.Failed(null));
    assertEquals(error, new ModelGateway.Failed(error).error());
    assertThrows(NullPointerException.class, () -> new ModelGateway.Unknown(null));
    assertEquals(error, new ModelGateway.Unknown(error).error());
  }

  /** 契约示例：admit 之后 run 在调用线程上同步推送增量并返回终态，close 与 run 都可释放名额。 */
  @Test
  void admittedRunsSynchronouslyAndDeliversEventsToTheSink() {
    List<ProviderStreamEvent> received = new ArrayList<>();
    ModelGateway gateway =
        SingleModelGateway.of(
            execution ->
                new ModelGateway.Admitted() {
                  @Override
                  public ModelGateway.Outcome run(ModelGateway.Sink sink) {
                    sink.onEvent(new ProviderStreamEvent.TextDelta("hello"));
                    return new ModelGateway.Succeeded(
                        new ProviderCompletion(
                            new ProviderResponse(
                                "hello",
                                null,
                                List.of(),
                                GenerationStopReason.COMPLETE,
                                new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L),
                                null,
                                null)));
                  }

                  @Override
                  public void close() {
                    // 名额释放幂等
                  }
                });
    ModelGateway.Admission admission =
        gateway.admit(
            new ModelGateway.Execution(
                id(7L), 1, ProviderType.OPENAI, PortTestData.providerRequest(), TURN_IDENTITY));
    ModelGateway.Admitted admitted = (ModelGateway.Admitted) admission;
    ModelGateway.Outcome outcome = admitted.run(received::add);
    assertEquals(List.of(new ProviderStreamEvent.TextDelta("hello")), received);
    assertTrue(outcome instanceof ModelGateway.Succeeded);
  }
}
