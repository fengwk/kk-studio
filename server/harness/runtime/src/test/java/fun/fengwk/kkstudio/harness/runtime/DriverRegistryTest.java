package fun.fengwk.kkstudio.harness.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;

import java.util.UUID;

class DriverRegistryTest {
  @Test
  void routesAgentReferencesOnlyToRegisteredDrivers() {
    var externalDriver = new FakeAgentDriver("external");
    var registry = new DriverRegistry(new FakeAgentDriver("builtin"), externalDriver);

    var missingAgent = new TurnIdentity.AgentRef(new UUID(0L, 1L), new UUID(0L, 2L), "missing");
    var error = assertThrows(DomainException.class, () -> registry.of(missingAgent.driverId()));
    assertEquals(DomainErrorCode.VALIDATION, error.code());
    assertEquals("execution", error.resource());
    assertEquals("driver is not installed: missing", error.getMessage());

    var externalAgent = new TurnIdentity.AgentRef(new UUID(0L, 1L), new UUID(0L, 2L), "external");
    assertSame(externalDriver, registry.of(externalAgent.driverId()));
  }
}
