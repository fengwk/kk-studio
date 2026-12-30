package fun.fengwk.kkstudio.harness.environment.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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

  @Test
  void negotiationRequiresRegisteredVersionAndExactIdeBuild() {
    int mcpVersion = 4;
    int ideVersion = 6;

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
