package fun.fengwk.kkstudio.harness.builtin.processor;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

class ModelAttemptVisibilityTest extends ModelProcessorTestSupport {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void firstLiveDeltaDependsOnWhetherPushPrecedesFailure(boolean pushFirst) {
    var scheduler = new ManualPushScheduler();
    schedulers.add(scheduler);
    var delay = Duration.ofSeconds(5);
    var retry = new InvocationRetryPolicy(1, InvocationRetryBackoffStrategy.FIXED, delay, delay);
    var stream = new ModelStreamConfig(Duration.ofMillis(50), 32, 65536, Duration.ofDays(1));
    var fixture = new Fixture(retry, requestSpec(), scheduler, false, stream);
    var partial = new ProviderStreamEvent.TextDelta("partial");
    var recovered = new ProviderStreamEvent.TextDelta("recovered");
    var first = start(fixture);
    first.event(partial);
    assertNotNull(scheduler.tick);
    assertTrue(deltas(fixture.sink).isEmpty());
    if (pushFirst) {
      scheduler.tick.run();
      awaitTrue(() -> !deltas(fixture.sink).isEmpty());
      assertEquals(List.of(partial), deltas(fixture.sink));
    }
    assertNull(model(fixture.store, fixture.invocationId).streamCheckpoint());
    first.fail(new ModelInvocationError(ProviderErrorKind.TRANSIENT, "disconnect"));
    assertTrue(scheduler.timer.isCancelled());
    var failures = model(fixture.store, fixture.invocationId).failedAttempts();
    assertEquals(1, failures.size());
    assertEquals("partial", failures.getFirst().text());
    assertEquals(pushFirst ? List.of(partial) : List.of(), deltas(fixture.sink));

    fixture.clock.advance(delay);
    var second = start(fixture);
    second.event(recovered);
    scheduler.tick.run();
    awaitTrue(() -> deltas(fixture.sink).contains(recovered));
    second.succeed(response("recovered", GenerationStopReason.COMPLETE));
    assertEquals(
        pushFirst ? List.of(partial, recovered) : List.of(recovered), deltas(fixture.sink));
    assertEquals(
        pushFirst ? List.of(1, 2) : List.of(2),
        fixture.sink.events.stream()
            .filter(RealtimeEvent.ModelDelta.class::isInstance)
            .map(RealtimeEvent.ModelDelta.class::cast)
            .map(RealtimeEvent.ModelDelta::attempt)
            .toList());
    assertTrue(checkpoints(fixture.sink).isEmpty());
  }

  private ControlledRun start(Fixture fixture) {
    fixture.gateway.queueControlled();
    assertEquals(
        ProcessResult.STARTED,
        fixture.processor.process(claim(fixture.store, fixture.invocationId)));
    return fixture.gateway.controlled(fixture.invocationId);
  }

  private static final class ManualPushScheduler extends ScheduledThreadPoolExecutor {
    volatile Runnable tick;
    volatile ScheduledFuture<?> timer;

    ManualPushScheduler() {
      super(1);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(
        Runnable task, long initial, long delay, TimeUnit unit) {
      if (unit.toMillis(delay) != 50) {
        return super.scheduleWithFixedDelay(task, initial, delay, unit);
      }
      tick = task;
      // 保留可取消的定时器，推送只由测试线程显式触发。
      timer = super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
      return timer;
    }
  }
}
