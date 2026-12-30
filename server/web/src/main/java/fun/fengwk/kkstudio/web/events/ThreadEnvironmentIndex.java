package fun.fengwk.kkstudio.web.events;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource.Event;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** One local environment upstream, indexed by actual snapshot dependencies. */
final class ThreadEnvironmentIndex {
  private final NotificationInvalidationSource source;
  private final BiFunction<Long, HarnessThreadSnapshotDTO, Set<Long>> placements;
  private final Map<Long, Set<Watch>> dependents = new HashMap<>();
  private final Set<Watch> watches = new HashSet<>();
  private final Set<Watch> reading = new HashSet<>();

  /** Watches without a known complete dependency index receive every environment hint. */
  private final Set<Watch> unindexed = new HashSet<>();

  private Runnable release;

  ThreadEnvironmentIndex(
      NotificationInvalidationSource source,
      BiFunction<Long, HarnessThreadSnapshotDTO, Set<Long>> placements) {
    this.source = source;
    this.placements = placements;
  }

  Watch watch(Runnable request) {
    Watch watch = new Watch(request);
    synchronized (this) {
      watches.add(watch);
      unindexed.add(watch);
      if (watches.size() == 1) {
        try {
          // Subscribe under monitor so a concurrent last close cannot release this handle.
          release = source.subscribe(null, this::invalidate);
        } catch (RuntimeException failure) {
          watches.remove(watch);
          unindexed.remove(watch);
          throw failure;
        }
      }
    }
    return watch;
  }

  private void invalidate(Event event) {
    List<Watch> targets;
    synchronized (this) {
      if (event instanceof Event.Changed changed) {
        for (Watch watch : reading) {
          watch.hints.add(changed.key());
        }
        Set<Watch> matched = new LinkedHashSet<>(dependents.getOrDefault(changed.key(), Set.of()));
        matched.addAll(unindexed);
        targets = List.copyOf(matched);
      } else {
        targets = List.copyOf(watches);
      }
    }
    for (Watch watch : targets) {
      boolean active;
      synchronized (this) {
        active = !watch.closed;
      }
      if (active) {
        watch.request.run();
      }
    }
  }

  final class Watch {
    private final Runnable request;
    private final Set<Long> hints = new HashSet<>();
    private Set<Long> dependencies = Set.of();
    private boolean closed;

    private Watch(Runnable request) {
      this.request = request;
    }

    // Start listening before any authoritative read. Reconcile hints against the new
    // dependencies atomically with replacing the previous index entries.
    void begin() {
      synchronized (ThreadEnvironmentIndex.this) {
        if (!closed && watches.contains(this)) {
          reading.add(this);
        }
      }
    }

    void update(Long threadId, List<HarnessThreadSnapshotDTO> snapshots) {
      Set<Long> next = new HashSet<>(placements.apply(threadId, snapshots.getFirst()));
      for (var snapshot : snapshots) {
        for (var tool : snapshot.getToolInvocations()) {
          if (tool.getRequiredEnvironmentId() != null) {
            next.add(
                DecimalLongs.parsePositive(
                    tool.getRequiredEnvironmentId(), "requiredEnvironmentId"));
          }
        }
      }
      boolean missed;
      synchronized (ThreadEnvironmentIndex.this) {
        if (!reading.remove(this)) {
          return;
        }
        removeDependencies();
        unindexed.remove(this);
        dependencies = next;
        for (Long id : next) {
          dependents.computeIfAbsent(id, ignored -> new HashSet<>()).add(this);
        }
        missed = !closed && !Collections.disjoint(next, hints);
        hints.clear();
      }
      if (missed) {
        request.run();
      }
    }

    void abort() {
      boolean retry;
      synchronized (ThreadEnvironmentIndex.this) {
        reading.remove(this);
        if (!closed) {
          unindexed.add(this);
        }
        // Retry once after hints from this read; clear them so a persistent failure stops here.
        retry = !closed && !hints.isEmpty();
        hints.clear();
      }
      if (retry) {
        request.run();
      }
    }

    private void removeDependencies() {
      for (Long id : dependencies) {
        Set<Watch> folder = dependents.get(id);
        folder.remove(this);
        if (folder.isEmpty()) {
          dependents.remove(id);
        }
      }
    }

    void close() {
      Runnable closeUpstream = null;
      synchronized (ThreadEnvironmentIndex.this) {
        if (closed) {
          return;
        }
        closed = true;
        abort();
        removeDependencies();
        unindexed.remove(this);
        hints.clear();
        watches.remove(this);
        if (watches.isEmpty()) {
          closeUpstream = release;
          release = null;
        }
      }
      if (closeUpstream != null) {
        closeUpstream.run();
      }
    }
  }
}
