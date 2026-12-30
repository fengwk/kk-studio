package fun.fengwk.kkstudio.platform.orchestration;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage.Upload;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Node-local admission, upload retention and receipts for one-shot file-backed calls. Storage
 * expiry handles node loss.
 */
@Slf4j
@Component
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

  record Binding(Long executionId, Execution execution, String pluginId, String tool) {}

  record FileArgument(String key, String name, String mediaType, long size, String sha256) {}

  sealed interface Reply {}

  enum Decision implements Reply {
    INVALID,
    FORBIDDEN,
    UNAVAILABLE,
    FAILED,
    CREDENTIALS_REQUIRED,
    TRANSFER_UNAVAILABLE,
    RESERVATION_FAILED,
    VERIFICATION_FAILED,
    MATERIALIZATION_FAILED,
    UNKNOWN,
    CANCELLED,
    ACK
  }

  /** Freeze the projected payload and its full wire cost, not the underlying signed resources. */
  record Receipt(String json, int serializedSize) implements Reply {}

  static final class Entry {
    final Binding binding;
    final long revision;
    final PluginTool.Definition definition;
    final Map<String, Long> uploads = new LinkedHashMap<>();
    // Written by the invocation while RUNNING; settlement makes it visible to cleanup.
    final Set<Long> stagedOutputs = new LinkedHashSet<>();
    Phase phase = Phase.RESERVING;
    long expires = System.nanoTime() + TTL;
    Reply receipt;
    boolean uncertain;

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

  Reply reserve(
      UUID operation,
      Binding binding,
      long revision,
      PluginTool.Definition definition,
      List<FileArgument> files,
      Function<Map<String, Upload>, Receipt> project) {
    if (files.isEmpty() || files.size() > 32) {
      return Decision.INVALID;
    }
    var keys = new LinkedHashSet<String>();
    for (var file : files) {
      if (file == null
          || file.key() == null
          || !keys.add(file.key())
          || !definition.fileParameters().contains(file.key())) {
        return Decision.INVALID;
      }
    }
    var entry = begin(operation, binding, revision, definition);
    if (entry == null) {
      return Decision.TRANSFER_UNAVAILABLE;
    }
    try {
      Map<String, Upload> signed = new LinkedHashMap<>();
      for (var file : files) {
        var upload = storage.reserve(file.name(), file.mediaType(), file.size(), file.sha256());
        entry.uploads.put(file.key(), upload.id());
        signed.put(file.key(), upload);
      }
      var response = project.apply(signed);
      synchronized (entry) {
        entry.phase = Phase.RESERVED;
      }
      return response;
    } catch (RuntimeException failure) {
      settle(entry, Decision.RESERVATION_FAILED);
      return Decision.RESERVATION_FAILED;
    }
  }

  Reply invoke(UUID operation, Binding binding, Function<Entry, Reply> action) {
    var entry = find(operation, binding);
    if (entry == null) {
      return Decision.UNKNOWN;
    }
    synchronized (entry) {
      if (entry.phase != Phase.RESERVED) {
        return entry.receipt == null ? Decision.UNKNOWN : entry.receipt;
      }
      entry.phase = Phase.RUNNING;
    }
    // Do not hold the monitor while using the plugin, projecting results or releasing files.
    var result = action.apply(entry);
    settle(entry, result);
    return result;
  }

  Reply abort(UUID operation, Binding binding) {
    var entry = find(operation, binding);
    if (entry != null) {
      synchronized (entry) {
        if (entry.phase != Phase.RESERVED) {
          return Decision.ACK;
        }
        entry.phase = Phase.SETTLED;
      }
      settle(entry, Decision.CANCELLED);
    }
    return Decision.ACK;
  }

  Reply status(UUID operation, Binding binding) {
    var entry = find(operation, binding);
    if (entry == null) {
      return Decision.UNKNOWN;
    }
    synchronized (entry) {
      return entry.receipt == null ? Decision.UNKNOWN : entry.receipt;
    }
  }

  void settle(Entry entry, Reply receipt) {
    synchronized (entry) {
      entry.phase = Phase.SETTLED;
      entry.expires = System.nanoTime() + TTL;
      if (!(receipt instanceof Receipt payload) || payload.serializedSize() <= MAX_RECEIPT_BYTES) {
        entry.receipt = receipt;
      }
    }
    if (!entry.uncertain) {
      releaseUploads(entry);
    }
  }

  void release(Long upload) {
    try {
      storage.release(upload);
    } catch (RuntimeException failure) {
      // The durable storage expiry path remains responsible for this reservation.
      log.warn("Could not release plugin upload; storage expiry will reclaim it");
    }
  }

  private void releaseUploads(Entry entry) {
    Set<Long> uploads;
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

  @PreDestroy
  void stop() {
    cleanup.shutdownNow();
  }
}
