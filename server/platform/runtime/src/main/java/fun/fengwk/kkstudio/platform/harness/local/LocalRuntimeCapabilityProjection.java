package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalRuntimeEvidence;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessLocalRuntimeCapabilitiesDTO;

import java.util.UUID;

/** Called while the Thread snapshot's row lock is still held; no network probe on reads. */
@Component
public class LocalRuntimeCapabilityProjection {
  private final HarnessStore store;

  public LocalRuntimeCapabilityProjection(HarnessStore store) {
    this.store = store;
  }

  public HarnessLocalRuntimeCapabilitiesDTO project(ThreadSnapshot snapshot) {
    var thread = snapshot.thread();
    var state = snapshot.entryState();
    var active = snapshot.activeIdentity();
    var anchor =
        state.openTurnStartEntry() != null
            ? state.openTurnStartEntry()
            : state.referencedTurnStartEntry();
    var selection = state.baseSettings().execution();
    var identity = active;
    if (identity == null
        && anchor != null
        && anchor.payload() instanceof TurnStartPayload start
        && thread.id().equals(start.ownerThreadId())
        && start.identity() != null
        && start.identity().agent().settings().equals(state.baseSettings())) {
      identity = start.identity();
    }
    if (identity == null) {
      if (selection == null || !LocalAgentDriver.ID.equals(selection.driver())) {
        return null;
      }
      String runtime =
          HarnessJson.STRICT_DECIMAL
              .readTree(selection.settingsJson())
              .required("runtime")
              .asString();
      return new HarnessLocalRuntimeCapabilitiesDTO(runtime, null, false, false, false, false);
    }
    if (!LocalAgentDriver.ID.equals(identity.agent().driverId())) {
      return null;
    }
    var evidence = LocalRuntimeEvidence.from(identity.agent());
    JsonNode session = active == null || anchor == null ? null : session(thread.id(), anchor.id());
    return new HarnessLocalRuntimeCapabilitiesDTO(
        evidence.runtime(),
        evidence.version(),
        session != null && evidence.steer(session),
        session != null && evidence.answer(session),
        evidence.compact(session),
        evidence.nativeAgent());
  }

  private JsonNode session(UUID threadId, UUID turnStartEntryId) {
    return store.transaction(
        tx ->
            tx.driverStorage(LocalAgentDriver.ID, LocalTurnStore.class).openTurns(threadId).stream()
                .filter(turn -> turn.endEntryId() == null)
                .findFirst()
                .map(
                    turn ->
                        HarnessJson.STRICT_DECIMAL
                            .readTree(turn.journal())
                            .path("sessionCapabilities"))
                .orElseGet(() -> HarnessJson.STRICT_DECIMAL.createObjectNode()));
  }
}
