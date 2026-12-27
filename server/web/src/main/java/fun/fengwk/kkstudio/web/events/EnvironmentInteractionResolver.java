package fun.fengwk.kkstudio.web.events;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource.Event;
import fun.fengwk.kkstudio.web.events.ApplicationEventHub.Signal;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;

/** Resolve environment hints off LISTEN; changed roots still pass send-time admission. */
@Slf4j
record EnvironmentInteractionResolver(Executor executor, Function<UUID, List<UUID>> roots) {
  void resolve(Event event, int maxRootHints, Consumer<Signal> sink) {
    if (!(event instanceof Event.Changed changed)) {
      sink.accept(new Signal.Resync());
      return;
    }
    try {
      executor.execute(
          () -> {
            List<UUID> affected;
            try {
              affected = List.copyOf(new LinkedHashSet<>(roots.apply(changed.key())));
            } catch (RuntimeException failure) {
              log.warn(
                  "interaction root lookup failed; errorType={}",
                  failure.getClass().getSimpleName());
              sink.accept(new Signal.Resync());
              return;
            }
            if (affected.size() >= Math.max(1, maxRootHints)) {
              sink.accept(new Signal.Resync());
              return;
            }
            for (UUID root : affected) {
              sink.accept(new Signal.InteractionsChanged(root));
            }
          });
    } catch (RejectedExecutionException rejected) {
      log.warn("interaction root lookup rejected");
      sink.accept(new Signal.Resync());
    }
  }
}
