package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;

import java.util.Set;

class DriverRegistryTest {
  @Test
  void routesAgentReferencesOnlyToRegisteredDrivers() {
    var externalDriver = new FakeAgentDriver("external");
    var registry = new DriverRegistry(new FakeAgentDriver("builtin"), externalDriver);

    var missingAgent = new TurnIdentity.AgentRef(TestIds.id(1L), TestIds.id(2L), "missing");
    var error = assertThrows(DomainException.class, () -> registry.of(missingAgent.driverId()));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals("execution", error.resource());
    assertEquals("driver is not installed: missing", error.getMessage());

    var externalAgent = new TurnIdentity.AgentRef(TestIds.id(1L), TestIds.id(2L), "external");
    assertSame(externalDriver, registry.of(externalAgent.driverId()));
  }

  @Test
  void publicSettingFieldsComeOnlyFromRegisteredDrivers() {
    var externalDriver =
        new FakeAgentDriver("external").withPublicSettingFields(Set.of("model", "effort"));
    var registry = new DriverRegistry(externalDriver, new FakeAgentDriver("quiet"));

    assertEquals(Set.of("model", "effort"), registry.publicSettingFields("external"));
    assertEquals(Set.of(), registry.publicSettingFields("quiet"));
    assertEquals(Set.of(), registry.publicSettingFields("missing"));
  }
}
