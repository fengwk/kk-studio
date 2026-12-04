package fun.fengwk.kkstudio.common.notification;

import java.util.List;
import java.util.function.Consumer;

/** Publishes best-effort cross-node wake-up hints and registers application-lifetime listeners. */
public interface NotificationBus {

  /** Registers a hint in the current transaction: delivery follows commit, never rollback. */
  void publish(String topic, String payload);

  /** Publishes a caller-bounded, ordered batch with the same transaction semantics as publish. */
  void publishAll(String topic, List<String> payloads);

  /**
   * Registers callbacks for the lifetime of the bus. On connection establishment, reconnect or a
   * detected delivery gap, resync rereads authoritative state instead of replaying messages.
   */
  void subscribe(String topic, Consumer<String> onMessage, Runnable onResync);
}
