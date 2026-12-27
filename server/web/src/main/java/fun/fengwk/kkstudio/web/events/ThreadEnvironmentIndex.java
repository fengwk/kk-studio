package fun.fengwk.kkstudio.web.events;

import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource.Event;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

/** One local environment upstream, indexed by actual snapshot dependencies. */
final class ThreadEnvironmentIndex {
  private final NotificationInvalidationSource source;
  private final BiFunction<UUID, HarnessThreadSnapshotDTO, Set<UUID>> placements;
  private final Map<UUID, Set<Watch>> dependents = new HashMap<>();
  private final Set<Watch> watches = new HashSet<>();
  private final Set<Watch> reading = new HashSet<>();
  private Runnable release;

  ThreadEnvironmentIndex(
      NotificationInvalidationSource source,
      BiFunction<UUID, HarnessThreadSnapshotDTO, Set<UUID>> placements) {
    this.source = source;
    this.placements = placements;
  }

  Watch watch(Runnable request) {
    Watch watch = new Watch(request);
    synchronized (this) {
      if (watches.isEmpty()) {
        // Subscribe under monitor: source callbacks only queue tasks and never block.
        release = source.subscribe(null, this::invalidate);
      }
      watches.add(watch);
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
        targets = List.copyOf(dependents.getOrDefault(changed.key(), Set.of()));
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
    private final Set<UUID> hints = new HashSet<>();
    private Set<UUID> dependencies = Set.of();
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

    void update(UUID threadId, List<HarnessThreadSnapshotDTO> snapshots) {
      Set<UUID> next = new HashSet<>(placements.apply(threadId, snapshots.getFirst()));
      for (var snapshot : snapshots) {
        for (var tool : snapshot.getToolInvocations()) {
          if (tool.getRequiredEnvironmentId() != null) {
            next.add(UUID.fromString(tool.getRequiredEnvironmentId()));
          }
        }
      }
      boolean missed;
      synchronized (ThreadEnvironmentIndex.this) {
        if (!reading.remove(this)) {
          return;
        }
        removeDependencies();
        dependencies = next;
        for (UUID id : next) {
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
      synchronized (ThreadEnvironmentIndex.this) {
        reading.remove(this);
        hints.clear();
      }
    }

    private void removeDependencies() {
      for (UUID id : dependencies) {
        Set<Watch> group = dependents.get(id);
        group.remove(this);
        if (group.isEmpty()) {
          dependents.remove(id);
        }
      }
    }

    void close() {
      synchronized (ThreadEnvironmentIndex.this) {
        if (closed) {
          return;
        }
        closed = true;
        abort();
        removeDependencies();
        watches.remove(this);
        if (watches.isEmpty()) {
          release.run();
          release = null;
        }
      }
    }
  }
}
