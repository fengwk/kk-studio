package fun.fengwk.kkstudio.harness.environment.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonValues;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

class EnvironmentCapabilityRegistryTest {

  @Test
  void namesContainEveryCatalogToolAndProtocolCapabilityInDeterministicOrder() {
    List<String> names = new ArrayList<>(EnvironmentCapabilityRegistry.names());

    assertEquals(names.stream().sorted().toList(), names);
    assertTrue(
        names.containsAll(
            EnvironmentCapabilityTestFixtures.descriptors().stream()
                .map(descriptor -> descriptor.id().value())
                .toList()));
    assertTrue(names.containsAll(List.of("file", "exec", "ide", "local-agent", "lsp", "mcp")));
    assertThrows(
        UnsupportedOperationException.class, () -> EnvironmentCapabilityRegistry.names().add("x"));
  }

  private static ObjectNode readVersions() throws IOException {
    try (var input =
        EnvironmentCapabilityRegistry.class.getResourceAsStream("/capability-versions.json")) {
      return (ObjectNode)
          JsonValues.readTree(new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void missingIdeVersionRemovesBuildAndStreamMetadata(@TempDir Path root) throws Exception {
    Class<?> registry = EnvironmentCapabilityRegistry.class;
    var versions = readVersions();
    versions.remove("ide");
    Files.writeString(root.resolve("capability-versions.json"), versions.toString());
    URL classes = registry.getProtectionDomain().getCodeSource().getLocation();
    // Isolate the static registry and its resource without replacing application-wide state.
    try (var loader =
        new URLClassLoader(new URL[] {root.toUri().toURL(), classes}, registry.getClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            return name.startsWith(registry.getName())
                ? findClass(name)
                : super.loadClass(name, resolve);
          }

          @Override
          public URL getResource(String name) {
            return name.equals("capability-versions.json")
                ? findResource(name)
                : super.getResource(name);
          }
        }) {
      Class<?> isolated = loader.loadClass(registry.getName());
      assertEquals(
          EnvironmentCapabilityRegistry.names().stream()
              .filter(name -> !name.equals("ide"))
              .toList(),
          new ArrayList<>((Set<?>) isolated.getMethod("names").invoke(null)));
      assertEquals(
          false, isolated.getMethod("requiresRuntimeBuild", String.class).invoke(null, "ide"));
      Predicate<String> ide = "ide"::equals;
      assertEquals(
          false, isolated.getMethod("supportsIdeStream", Predicate.class).invoke(null, ide));
    }
  }

  @Test
  void negotiationRequiresRegisteredVersionAndExactIdeBuild() throws IOException {
    var versions = readVersions();
    int mcpVersion = versions.get("mcp").get("version").intValue();
    int ideVersion = versions.get("ide").get("version").intValue();

    assertTrue(EnvironmentCapabilityRegistry.matches(mcpVersion, "mcp", null, "trusted-build"));
    assertFalse(
        EnvironmentCapabilityRegistry.matches(mcpVersion + 1, "mcp", null, "trusted-build"));
    assertFalse(
        EnvironmentCapabilityRegistry.matches(mcpVersion, "unknown", null, "trusted-build"));
    assertTrue(
        EnvironmentCapabilityRegistry.matches(ideVersion, "ide", "4.0-kk.test", "4.0-kk.test"));
    assertFalse(
        EnvironmentCapabilityRegistry.matches(ideVersion - 1, "ide", "4.0-kk.test", "4.0-kk.test"));
    assertFalse(
        EnvironmentCapabilityRegistry.matches(ideVersion, "ide", "4.0-kk.other", "4.0-kk.test"));
    assertFalse(EnvironmentCapabilityRegistry.matches(ideVersion, "ide", "4.0-kk.test", null));
  }

  @Test
  void relayAdmissionMetadataIncludesIdeDataAsWellAsFileAndExec() {
    assertTrue(EnvironmentCapabilityRegistry.hasRelayCapability(Set.of("ide")::contains));
    assertTrue(EnvironmentCapabilityRegistry.hasRelayCapability(Set.of("file")::contains));
    assertTrue(EnvironmentCapabilityRegistry.hasRelayCapability(Set.of("exec")::contains));
    assertFalse(EnvironmentCapabilityRegistry.hasRelayCapability(Set.of("mcp")::contains));
    assertTrue(EnvironmentCapabilityRegistry.supportsTempPublication(Set.of("file")::contains));
    assertFalse(EnvironmentCapabilityRegistry.supportsTempPublication(Set.of("exec")::contains));
    assertTrue(EnvironmentCapabilityRegistry.supportsIdeStream(Set.of("ide")::contains));
    assertFalse(EnvironmentCapabilityRegistry.supportsIdeStream(Set.of("mcp")::contains));
    assertTrue(
        EnvironmentCapabilityRegistry.supportsAgentTurnStream(Set.of("local-agent")::contains));
    assertFalse(EnvironmentCapabilityRegistry.supportsAgentTurnStream(Set.of("ide")::contains));
  }
}
