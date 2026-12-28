package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalRuntimeEvidence;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.TurnDrivers;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalRuntimeCapabilitiesDTO;

/**
 * Called inside the same lock-free REPEATABLE READ transaction as the Thread snapshot read; no row
 * locks and no network probes on reads.
 *
 * <p>A native session binding outlives a switch to another Driver, so it is only projected while
 * the current or most recent own Turn runs on Local.
 */
@Component
public class LocalRuntimeCapabilityProjection {
  private final HarnessStore store;

  public LocalRuntimeCapabilityProjection(HarnessStore store) {
    this.store = store;
  }

  public HarnessLocalRuntimeCapabilitiesDTO project(ThreadSnapshot snapshot) {
    var thread = snapshot.thread();
    TurnIdentity identity =
        snapshot.activeIdentity() != null
            ? snapshot.activeIdentity()
            : TurnDrivers.latestOwnedIdentity(snapshot.entryState(), thread.id());
    if (identity == null || !LocalAgentDriver.ID.equals(identity.agent().driverId())) {
      return null;
    }
    return store.transaction(
        tx -> {
          LocalExecutionStore local =
              tx.driverStorage(LocalAgentDriver.ID, LocalExecutionStore.class);
          LocalExecutionStore.Binding binding = local.binding(thread.id()).orElse(null);
          if (binding == null) {
            return null;
          }
          LocalRuntimeEvidence evidence = binding.evidence();
          JsonNode session =
              local.openExecutions(thread.id()).stream()
                  .filter(turn -> turn.terminalEntryId() == null)
                  .findFirst()
                  .map(
                      turn -> {
                        JsonNode capabilities =
                            JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, turn.journal())
                                .get("sessionCapabilities");
                        return capabilities != null && capabilities.isObject()
                            ? capabilities
                            : null;
                      })
                  .orElse(null);
          return new HarnessLocalRuntimeCapabilitiesDTO(
              evidence.runtime(),
              evidence.version().isBlank() ? null : evidence.version(),
              session != null && evidence.steer(session),
              session != null && evidence.answer(session),
              evidence.approvals(),
              evidence.compact(),
              evidence.nativeAgent());
        });
  }
}
