package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

/** Frozen admission-time probe, narrowed by the actual opened session for live controls. */
public record LocalRuntimeEvidence(String runtime, String version, JsonNode probe) {
  public static LocalRuntimeEvidence from(AgentSnapshot agent) {
    var parameters = HarnessJson.STRICT_DECIMAL.readTree(agent.effectiveParameters());
    var settings = HarnessJson.STRICT_DECIMAL.readTree(agent.settings().execution().settingsJson());
    return new LocalRuntimeEvidence(
        settings.required("runtime").asString(),
        parameters.path("localRuntimeVersion").asString(null),
        parameters.path("localRuntimeCapabilities"));
  }

  public boolean steer(JsonNode session) {
    String kind = probe.path("steer").asString();
    return version != null
        && ("supported".equals(kind) || "handshake".equals(kind))
        && session.path("steer").asBoolean(false);
  }

  public boolean answer(JsonNode session) {
    return version != null
        && probe.path("answer").asBoolean(false)
        && session.path("answer").asBoolean(false);
  }

  public boolean compact(JsonNode session) {
    return version != null
        && probe.path("compact").asBoolean(false)
        && (session == null || session.path("compact").asBoolean(false));
  }

  public boolean nativeAgent() {
    return version != null && probe.path("nativeAgent").asBoolean(false);
  }
}
