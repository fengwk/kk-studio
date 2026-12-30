package fun.fengwk.kkstudio.web.events;

import static fun.fengwk.kkstudio.web.events.EventTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifications;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessChangeNotifications;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKey;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.ResourceKind;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Subscription;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 真实 PostgreSQL 通知回归：环境 changed 与重连 resync 分离，执行根才驱动交互 changed，环境 id 绝不作为交互 root。 */
class EnvironmentInteractionInvalidationPostgresIntegrationTest extends WebPostgresTestSupport {

  @Autowired private ApplicationEventHub hub;
  @Autowired private HarnessChangeNotifications harnessNotifications;
  @Autowired private JdbcTemplate jdbc;

  @MockitoBean(name = "applicationEventAdmissionExecutor")
  private Executor worker;

  @Test
  void environmentChangedNotificationInvalidatesEnvironmentAndInteractionReadModels() {
    List<Signal> interactionSignals = new CopyOnWriteArrayList<>();
    List<Signal> environmentSignals = new CopyOnWriteArrayList<>();
    Subscription interactionSubscription =
        hub.subscribe(
            new ResourceKey(ResourceKind.INTERACTIONS, null), interactionSignals::add, null);
    interactionSubscription.activate();
    try (Subscription environmentSubscription =
        hub.subscribe(
            new ResourceKey(ResourceKind.ENVIRONMENTS, null), environmentSignals::add, null)) {
      environmentSubscription.activate();

      Long environmentId = nextId();
      Long rootThreadId = nextId();
      Long unrelatedRoot = nextId();
      assertNotEquals(rootThreadId, environmentId);
      assertNotEquals(unrelatedRoot, rootThreadId);
      Long ownerId = WebAccountTestFixture.adminUserId(jdbc);
      jdbc.update(
          "insert into environment (id, owner_user_id, name, registration_token_hash, config) values (?, ?, ?,"
              + " encode(sha256(convert_to(?, 'UTF8')), 'hex'),"
              + " '{\"bashExecutable\":null,\"proxyUrl\":null}'::jsonb)",
          environmentId,
          ownerId,
          "notification-routing",
          "test-token-" + environmentId);
      long initialInteractionResyncs = countResyncs(interactionSignals);
      var pending = new ConcurrentLinkedQueue<Runnable>();
      doAnswer(
              call -> {
                pending.add(call.getArgument(0));
                return null;
              })
          .when(worker)
          .execute(any());
      notifyUntil(
          () ->
              environmentSignals.stream()
                  .anyMatch(signal -> signal instanceof Signal.EnvironmentChanged),
          EnvironmentChangeNotifications.CHANNEL,
          environmentId.toString());

      // Same LISTEN connection fences submission, not completion. Run the queued lookups
      // only after the direct root hint, including every repeated environment notification.
      notifyUntil(
          () ->
              interactionSignals.stream()
                  .anyMatch(
                      signal ->
                          signal instanceof Signal.InteractionsChanged changed
                              && rootThreadId.equals(changed.rootThreadId())),
          harnessNotifications.interactionsNotification().channel(),
          rootThreadId.toString());
      assertFalse(pending.isEmpty());
      while (!pending.isEmpty()) {
        pending.remove().run();
      }
      assertFalse(
          interactionSignals.stream()
              .anyMatch(
                  signal ->
                      signal instanceof Signal.InteractionsChanged changed
                          && !rootThreadId.equals(changed.rootThreadId())),
          "an environment id must never be delivered as an interaction root");
      assertEquals(
          0,
          countResyncs(interactionSignals) - initialInteractionResyncs,
          "valid environment ID resolves matching roots without a global interaction resync");

      long interactionResyncsBefore = countResyncs(interactionSignals);
      long environmentResyncsBefore = countResyncs(environmentSignals);
      notifyUntil(
          () ->
              countResyncs(interactionSignals) > interactionResyncsBefore
                  && countResyncs(environmentSignals) > environmentResyncsBefore,
          EnvironmentChangeNotifications.CHANNEL,
          "");
    } finally {
      interactionSubscription.close();
    }
  }

  /** 在 LISTEN 建立前投递的 NOTIFY 会丢失，因此这里按固定节奏重投直到观察到信号；断言只要求「曾经送达」，与投递次数无关。 */
  private void notifyUntil(BooleanSupplier observed, String channel, String payload) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (System.nanoTime() < deadline) {
      jdbc.queryForObject("select pg_notify(?, ?)", String.class, channel, payload);
      if (observed.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(100);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while awaiting notification delivery");
      }
    }
    throw new AssertionError(
        channel + " notification with payload '" + payload + "' was never delivered");
  }

  private static long countResyncs(List<Signal> signals) {
    return signals.stream().filter(signal -> signal instanceof Signal.Resync).count();
  }
}
