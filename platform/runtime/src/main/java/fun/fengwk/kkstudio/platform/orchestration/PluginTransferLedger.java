package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Node-local admission and receipts for one-shot file-backed calls. Storage expiry handles node
 * loss.
 */
@Slf4j
final class PluginTransferLedger {
  private static final long TTL = Duration.ofMinutes(5).toNanos();
  private static final int MAX_ENTRIES = 1024;
  private static final int MAX_RECEIPT_BYTES = 256 << 10;

  enum Phase {
    RESERVING,
    RESERVED,
    RUNNING,
    SETTLED
  }

  record Binding(UUID executionId, Execution execution, String target) {}

  static final class Entry {
    final Binding binding;
    final Map<String, UUID> uploads = new LinkedHashMap<>();
    Phase phase = Phase.RESERVING;
    long expires = System.nanoTime() + TTL;
    ExecutionResult receipt;

    Entry(Binding binding) {
      this.binding = binding;
    }
  }

  private final PluginExecutionStorage storage;
  private final Map<UUID, Entry> entries = new LinkedHashMap<>();
  private final ScheduledExecutorService cleanup;

  PluginTransferLedger(PluginExecutionStorage storage) {
    this.storage = storage;
    cleanup =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              var thread = new Thread(runnable, "plugin-transfer-expiry");
              thread.setDaemon(true);
              return thread;
            });
    cleanup.scheduleWithFixedDelay(this::sweep, 1, 1, TimeUnit.MINUTES);
  }

  synchronized Entry begin(UUID id, Binding binding) {
    if (entries.size() >= MAX_ENTRIES || entries.containsKey(id)) {
      return null;
    }
    var entry = new Entry(binding);
    entries.put(id, entry);
    return entry;
  }

  synchronized Entry find(UUID id, Binding binding) {
    var entry = entries.get(id);
    return entry != null && entry.binding.equals(binding) ? entry : null;
  }

  void settle(Entry entry, ExecutionResult receipt, boolean retain) {
    synchronized (entry) {
      entry.phase = Phase.SETTLED;
      entry.expires = System.nanoTime() + TTL;
      if (receipt != null && receipt.getSerializedSize() <= MAX_RECEIPT_BYTES) {
        entry.receipt = receipt;
      }
    }
    if (!retain) {
      releaseInputs(entry);
    }
  }

  void release(UUID upload) {
    try {
      storage.release(upload);
    } catch (RuntimeException failure) {
      // The durable storage expiry path remains responsible for this reservation.
      log.warn("Could not release plugin upload; storage expiry will reclaim it");
    }
  }

  private void releaseInputs(Entry entry) {
    ArrayList<UUID> uploads;
    synchronized (entry) {
      uploads = new ArrayList<>(entry.uploads.values());
      entry.uploads.clear();
    }
    uploads.forEach(this::release);
  }

  void sweep() {
    var expired = new ArrayList<Entry>();
    synchronized (this) {
      var iterator = entries.values().iterator();
      while (iterator.hasNext()) {
        var entry = iterator.next();
        synchronized (entry) {
          if ((entry.phase == Phase.RESERVED || entry.phase == Phase.SETTLED)
              && System.nanoTime() - entry.expires >= 0) {
            entry.phase = Phase.SETTLED;
            expired.add(entry);
            iterator.remove();
          }
        }
      }
    }
    expired.forEach(this::releaseInputs);
  }

  void stop() {
    cleanup.shutdownNow();
  }
}
