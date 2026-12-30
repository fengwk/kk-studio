package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/** Owns the node's bounded, versioned instances. */
public final class PluginCatalogRuntime implements AutoCloseable {

  private final PluginRegistry registry;
  private final PluginConfigurationRepository repository;
  private final Contexts contexts;
  private final int maxEntries;
  private final Duration idleTimeout;
  private final Clock clock;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<Key, Entry> current = new LinkedHashMap<>(16, 0.75f, true);
  private int liveEntries;
  private boolean closed;

  @FunctionalInterface
  public interface Contexts {
    PluginContext create(UUID ownerUserId, Plugin plugin, PluginConfig config);
  }

  public PluginCatalogRuntime(
      PluginRegistry registry,
      PluginConfigurationRepository repository,
      Contexts contexts,
      int maxEntries,
      Duration idleTimeout,
      Clock clock) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.repository = Objects.requireNonNull(repository, "repository");
    this.contexts = Objects.requireNonNull(contexts, "contexts");
    if (maxEntries <= 0 || idleTimeout.isNegative() || idleTimeout.isZero()) {
      throw new IllegalArgumentException("plugin cache requires a positive bound and idle timeout");
    }
    this.maxEntries = maxEntries;
    this.idleTimeout = idleTimeout;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Lease all of the actor's installed plugins for tool discovery. */
  public Lease acquire(UUID ownerUserId) {
    requireOpen();
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    var entries = new ArrayList<Entry>();
    try {
      for (Plugin plugin : registry.plugins()) {
        entries.add(acquireEntry(ownerUserId, plugin));
      }
      return new Lease(
          PluginCatalogSnapshot.combine(entries.stream().map(entry -> entry.snapshot).toList()),
          entries);
    } catch (RuntimeException | Error failure) {
      entries.forEach(this::release);
      throw failure;
    }
  }

  /** Lease exactly one of the actor's plugins. No other plugin gains access to this context. */
  public Lease acquire(UUID ownerUserId, String pluginId) {
    requireOpen();
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = registry.find(pluginId).orElseThrow(() -> DomainException.notFound("plugin"));
    Entry entry = acquireEntry(ownerUserId, plugin);
    return new Lease(entry.snapshot, List.of(entry));
  }

  /** Recheck both configuration and credentials immediately before an MCP operation. */
  public void requireMcpAccess(UUID ownerUserId, PluginCatalogSnapshot.ConfiguredPlugin applied) {
    String pluginId = applied.descriptor().pluginId();
    Plugin plugin = registry.find(pluginId).orElseThrow(() -> DomainException.notFound("plugin"));
    var currentConfig = readConfig(new Key(ownerUserId, pluginId), plugin);
    var resolved =
        new PluginConfig(
            currentConfig.revision(),
            plugin.configurationSchema().resolveValues(currentConfig.valuesJson()));
    if (!applied.config().equals(resolved)) {
      throw configurationChanged();
    }
    var auth = plugin.authenticationSpec();
    if (!(auth instanceof PluginAuthSpec.None)) {
      var credential = applied.credentials().resolve();
      if (auth instanceof PluginAuthSpec.StaticKey key
          && JsonValues.readTree(credential.payloadJson())
              .path(key.secretField())
              .asString("")
              .isBlank()) {
        throw new PluginCredentialUnavailableException(
            PluginCredentialUnavailableReason.NOT_CONNECTED,
            "configured plugin credential is missing");
      }
    }
  }

  private Entry acquireEntry(UUID ownerUserId, Plugin plugin) {
    String pluginId = plugin.descriptor().pluginId();
    Key key = new Key(ownerUserId, pluginId);
    PluginConfig desired = readConfig(key, plugin);
    reapIdle();
    Entry existing;
    lock.lock();
    try {
      requireOpenLocked();
      existing = retainMatchingEntry(key, desired);
    } finally {
      lock.unlock();
    }
    if (existing != null) {
      return existing;
    }
    PluginCatalogSnapshot snapshot;
    try {
      snapshot =
          PluginCatalogSnapshot.build(
              new PluginRegistry(List.of(plugin)),
              Map.of(pluginId, desired),
              (definition, config) -> contexts.create(ownerUserId, definition, config));
    } catch (IllegalStateException failure) {
      throw DomainException.unavailable(
          "PLUGIN_NOT_APPLIED", "plugin configuration could not be applied on this node");
    }
    // Ensure the credential context was captured for the same committed configuration revision.
    Entry acquired = null;
    try {
      if (!desired.equals(readConfig(key, plugin))) {
        throw configurationChanged();
      }
      acquired = installOrReuse(key, desired, snapshot);
      return acquired;
    } finally {
      if (acquired == null || acquired.snapshot != snapshot) {
        try {
          snapshot.close();
        } catch (Error failure) {
          if (acquired != null) {
            release(acquired);
          }
          throw failure;
        }
      }
    }
  }

  private Entry retainMatchingEntry(Key key, PluginConfig desired) {
    Entry existing = current.get(key);
    if (existing != null && existing.config.equals(desired)) {
      existing.holders++;
      return existing;
    }
    return null;
  }

  private Entry installOrReuse(Key key, PluginConfig desired, PluginCatalogSnapshot snapshot) {
    while (true) {
      List<PluginCatalogSnapshot> closing = new ArrayList<>();
      lock.lock();
      try {
        requireOpenLocked();
        Entry matching = retainMatchingEntry(key, desired);
        if (matching != null) {
          return matching;
        }
        Entry existing = current.get(key);
        if (existing != null) {
          // A newer revision can be installed between the configuration recheck and this lock.
          if (existing.config.revision() > desired.revision()) {
            throw configurationChanged();
          }
          current.remove(key);
          retireLocked(existing, closing);
        }
        if (liveEntries >= maxEntries) {
          var iterator = current.values().iterator();
          while (iterator.hasNext()) {
            Entry victim = iterator.next();
            if (victim.holders == 0) {
              iterator.remove();
              retireLocked(victim, closing);
              break;
            }
          }
        }
        if (liveEntries >= maxEntries) {
          throw DomainException.unavailable("PLUGIN_CACHE_BUSY", "all plugin instances are in use");
        }
        if (closing.isEmpty()) {
          Entry created = new Entry(desired, snapshot);
          current.put(key, created);
          liveEntries++;
          return created;
        }
      } finally {
        lock.unlock();
      }
      closeSnapshots(closing);
    }
  }

  private static DomainException configurationChanged() {
    return DomainException.unavailable(
        "PLUGIN_NOT_APPLIED", "plugin configuration changed while applying it");
  }

  private PluginConfig readConfig(Key key, Plugin plugin) {
    return repository
        .find(key.ownerUserId(), key.pluginId())
        .map(row -> new PluginConfig(row.version(), row.valuesJson()))
        .orElseGet(() -> new PluginConfig(1, plugin.configurationSchema().defaultsJson()));
  }

  public void reapIdle() {
    List<PluginCatalogSnapshot> closing = new ArrayList<>();
    lock.lock();
    try {
      Instant cutoff = clock.instant().minus(idleTimeout);
      var iterator = current.values().iterator();
      while (iterator.hasNext()) {
        Entry entry = iterator.next();
        if (entry.holders == 0 && !entry.idleSince.isAfter(cutoff)) {
          iterator.remove();
          retireLocked(entry, closing);
        }
      }
    } finally {
      lock.unlock();
    }
    closeSnapshots(closing);
  }

  /** Retire cached instances without interrupting any outstanding lease. */
  public void clear() {
    List<PluginCatalogSnapshot> closing = new ArrayList<>();
    lock.lock();
    try {
      clearLocked(closing);
    } finally {
      lock.unlock();
    }
    closeSnapshots(closing);
  }

  private void clearLocked(List<PluginCatalogSnapshot> closing) {
    List<Entry> entries = List.copyOf(current.values());
    current.clear();
    entries.forEach(entry -> retireLocked(entry, closing));
  }

  private void retireLocked(Entry entry, List<PluginCatalogSnapshot> closing) {
    entry.retired = true;
    if (entry.holders == 0) {
      liveEntries--;
      closing.add(entry.snapshot);
    }
  }

  private void release(Entry entry) {
    List<PluginCatalogSnapshot> closing = new ArrayList<>();
    lock.lock();
    try {
      releaseLocked(entry, closing);
    } finally {
      lock.unlock();
    }
    closeSnapshots(closing);
  }

  private void releaseLocked(Entry entry, List<PluginCatalogSnapshot> closing) {
    if (--entry.holders == 0) {
      if (entry.retired) {
        liveEntries--;
        closing.add(entry.snapshot);
      } else {
        entry.idleSince = clock.instant();
      }
    }
  }

  /** 快照关闭只会抛出致命错误；全部关闭后再抛出首个。 */
  private void closeSnapshots(List<PluginCatalogSnapshot> closing) {
    Error fatal = null;
    for (PluginCatalogSnapshot snapshot : closing) {
      try {
        snapshot.close();
      } catch (Error error) {
        if (fatal == null) {
          fatal = error;
        }
      }
    }
    if (fatal != null) {
      throw fatal;
    }
  }

  private void requireOpen() {
    lock.lock();
    try {
      requireOpenLocked();
    } finally {
      lock.unlock();
    }
  }

  private void requireOpenLocked() {
    if (closed) {
      throw new IllegalStateException("plugin catalog runtime is closed");
    }
  }

  @Override
  public void close() {
    List<PluginCatalogSnapshot> closing = new ArrayList<>();
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      clearLocked(closing);
    } finally {
      lock.unlock();
    }
    closeSnapshots(closing);
  }

  private record Key(UUID ownerUserId, String pluginId) {}

  private static final class Entry {
    private final PluginConfig config;
    private final PluginCatalogSnapshot snapshot;
    private int holders = 1;
    private Instant idleSince;
    private boolean retired;

    private Entry(PluginConfig config, PluginCatalogSnapshot snapshot) {
      this.config = config;
      this.snapshot = snapshot;
    }
  }

  public final class Lease implements AutoCloseable {
    private final PluginCatalogSnapshot snapshot;
    private final List<Entry> entries;
    private boolean released;

    private Lease(PluginCatalogSnapshot snapshot, List<Entry> entries) {
      this.snapshot = snapshot;
      this.entries = entries;
    }

    public PluginCatalogSnapshot snapshot() {
      return snapshot;
    }

    @Override
    public void close() {
      List<PluginCatalogSnapshot> closing = new ArrayList<>();
      lock.lock();
      try {
        if (!released) {
          released = true;
          entries.forEach(entry -> releaseLocked(entry, closing));
        }
      } finally {
        lock.unlock();
      }
      closeSnapshots(closing);
    }
  }
}
