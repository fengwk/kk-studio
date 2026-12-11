package fun.fengwk.kkstudio.harness.environment.capability;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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

  private static final Metadata BASE_METADATA = new Metadata(false, false, false, false, false);
  private static final Map<String, Integer> VERSIONS = loadVersions();
  private static final Map<String, Metadata> METADATA = createMetadata();
  private static final Set<String> NAMES =
      Collections.unmodifiableSet(new LinkedHashSet<>(new TreeSet<>(VERSIONS.keySet())));

  private EnvironmentCapabilityRegistry() {}

  /** Returns every registered capability name in deterministic lexical order. */
  public static Set<String> names() {
    return NAMES;
  }

  /** Whether this capability requires a build identifier in its advertisement. */
  public static boolean requiresRuntimeBuild(String name) {
    Metadata metadata = metadata(name);
    return metadata != null && metadata.runtimeBuildRequired();
  }

  /** Whether this name, version and optional build satisfy the registered capability contract. */
  public static boolean matches(
      int version, String name, String advertisedBuild, String trustedRuntimeBuild) {
    Objects.requireNonNull(name, "name");
    Integer registeredVersion = VERSIONS.get(name);
    Metadata metadata = METADATA.get(name);
    if (registeredVersion == null || metadata == null || version != registeredVersion) {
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

  /** Returns the registered protocol version for a known capability. */
  public static int version(String name) {
    Integer version = VERSIONS.get(Objects.requireNonNull(name, "name"));
    if (version == null) {
      throw new IllegalArgumentException("unknown Environment capability: " + name);
    }
    return version;
  }

  private static Metadata metadata(String name) {
    return METADATA.get(Objects.requireNonNull(name, "name"));
  }

  private static Map<String, Metadata> createMetadata() {
    Map<String, Metadata> metadata = new TreeMap<>();
    VERSIONS.keySet().forEach(name -> metadata.put(name, BASE_METADATA));
    metadata.put("file", new Metadata(false, true, true, false, false));
    metadata.put("exec", new Metadata(false, true, false, false, false));
    metadata.put("ide", new Metadata(true, true, false, true, false));
    metadata.put("local-agent", new Metadata(false, false, false, false, true));
    return Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
  }

  private static Map<String, Integer> loadVersions() {
    String resource = "/capability-versions.json";
    try (InputStream input = EnvironmentCapabilityRegistry.class.getResourceAsStream(resource)) {
      if (input == null) {
        throw new IllegalStateException(
            "missing capability version registry resource: " + resource);
      }
      JsonNode root = JsonValues.readTree(new String(input.readAllBytes(), StandardCharsets.UTF_8));
      if (!root.isObject()) {
        throw new IllegalStateException("capability version registry must be an object");
      }
      Map<String, Integer> versions = new TreeMap<>();
      for (Map.Entry<String, JsonNode> entry : root.properties()) {
        JsonNode value = entry.getValue();
        JsonNode version = value.isObject() ? value.get("version") : null;
        if (entry.getKey().isBlank()
            || version == null
            || !version.isIntegralNumber()
            || !version.canConvertToInt()
            || version.intValue() <= 0) {
          throw new IllegalStateException(
              "invalid capability version registry entry: " + entry.getKey());
        }
        versions.put(entry.getKey(), version.intValue());
      }
      return Collections.unmodifiableMap(new LinkedHashMap<>(versions));
    } catch (IOException error) {
      throw new UncheckedIOException("failed to read capability version registry", error);
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException("invalid capability version registry", error);
    }
  }
}
