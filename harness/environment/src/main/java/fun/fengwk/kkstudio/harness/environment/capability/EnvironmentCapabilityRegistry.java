package fun.fengwk.kkstudio.harness.environment.capability;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Registry of capabilities understood by Studio's current Environment protocol.
 *
 * <p>Atomic execution tools come from {@link EnvironmentCapabilityCatalog}; protocol capabilities
 * are registered here with the transport metadata needed for negotiation and stream admission.
 */
public final class EnvironmentCapabilityRegistry {

  private record Metadata(
      boolean runtimeBuildRequired,
      boolean relay,
      boolean tempPublication,
      boolean ideStream,
      boolean agentTurnStream) {}

  private static final Metadata DEFAULT = new Metadata(false, false, false, false, false);
  private static final Map<String, Metadata> METADATA = createMetadata();
  private static final Set<String> NAMES =
      Collections.unmodifiableSet(new LinkedHashSet<>(new TreeSet<>(METADATA.keySet())));

  private EnvironmentCapabilityRegistry() {}

  /** Returns every registered capability name in deterministic lexical order. */
  public static Set<String> names() {
    return NAMES;
  }

  /** Whether this capability requires a build identifier in its advertisement. */
  public static boolean requiresRuntimeBuild(String name) {
    return metadata(name).runtimeBuildRequired();
  }

  /** Whether this name, version and optional build satisfy the registered capability contract. */
  public static boolean matches(
      int version, String name, String advertisedBuild, String trustedRuntimeBuild) {
    Metadata metadata = METADATA.get(Objects.requireNonNull(name, "name"));
    if (metadata == null || version != 1) {
      return false;
    }
    if (metadata.runtimeBuildRequired()) {
      return trustedRuntimeBuild != null && trustedRuntimeBuild.equals(advertisedBuild);
    }
    return advertisedBuild == null;
  }

  /** Whether the enabled set contains a capability whose peer traffic uses a relay stream. */
  public static boolean hasRelayCapability(Predicate<String> enabled) {
    Objects.requireNonNull(enabled, "enabled");
    return METADATA.entrySet().stream()
        .anyMatch(entry -> entry.getValue().relay() && enabled.test(entry.getKey()));
  }

  /** Whether temporary-publication reports are enabled for the negotiated capability set. */
  public static boolean supportsTempPublication(Predicate<String> enabled) {
    return anyEnabled(enabled, Metadata::tempPublication);
  }

  /** Whether the negotiated capability set admits Studio-originated IDE data streams. */
  public static boolean supportsIdeStream(Predicate<String> enabled) {
    return anyEnabled(enabled, Metadata::ideStream);
  }

  /** Whether the negotiated capability set admits Studio-originated local-agent turns. */
  public static boolean supportsAgentTurnStream(Predicate<String> enabled) {
    return anyEnabled(enabled, Metadata::agentTurnStream);
  }

  private static boolean anyEnabled(Predicate<String> enabled, Predicate<Metadata> property) {
    Objects.requireNonNull(enabled, "enabled");
    return METADATA.entrySet().stream()
        .anyMatch(entry -> property.test(entry.getValue()) && enabled.test(entry.getKey()));
  }

  private static Metadata metadata(String name) {
    return METADATA.getOrDefault(Objects.requireNonNull(name, "name"), DEFAULT);
  }

  private static Map<String, Metadata> createMetadata() {
    Map<String, Metadata> metadata = new TreeMap<>();
    EnvironmentCapabilityCatalog.descriptors()
        .forEach(descriptor -> metadata.put(descriptor.id().value(), DEFAULT));
    metadata.put("file", new Metadata(false, true, true, false, false));
    metadata.put("exec", new Metadata(false, true, false, false, false));
    metadata.put("ide", new Metadata(true, true, false, true, false));
    metadata.put("local-agent", new Metadata(false, false, false, false, true));
    metadata.put("lsp", DEFAULT);
    metadata.put("mcp", DEFAULT);
    return Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
  }
}
