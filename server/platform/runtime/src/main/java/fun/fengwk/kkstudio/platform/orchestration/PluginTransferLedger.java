package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Node-local admission, upload retention and receipts for one-shot file-backed calls. Storage
 * expiry handles node loss.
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

  record Binding(UUID executionId, Execution execution, String server, String tool) {}

  static final class Entry {
    final Binding binding;
    final long revision;
    final PluginTool.Definition definition;
    final Map<String, UUID> uploads = new LinkedHashMap<>();
    // Written by the invocation while RUNNING; settlement makes it visible to cleanup.
    final Set<UUID> stagedOutputs = new LinkedHashSet<>();
    Phase phase = Phase.RESERVING;
    long expires = System.nanoTime() + TTL;
    ExecutionResult receipt;

    Entry(Binding binding, long revision, PluginTool.Definition definition) {
      this.binding = binding;
      this.revision = revision;
      this.definition = definition;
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

  synchronized Entry begin(
      UUID id, Binding binding, long revision, PluginTool.Definition definition) {
    if (entries.size() >= MAX_ENTRIES || entries.containsKey(id)) {
      return null;
    }
    var entry = new Entry(binding, revision, definition);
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
      releaseUploads(entry);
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

  private void releaseUploads(Entry entry) {
    Set<UUID> uploads;
    synchronized (entry) {
      uploads = new LinkedHashSet<>(entry.uploads.values());
      uploads.addAll(entry.stagedOutputs);
      entry.uploads.clear();
      entry.stagedOutputs.clear();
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
    expired.forEach(this::releaseUploads);
  }

  void stop() {
    cleanup.shutdownNow();
  }
}
