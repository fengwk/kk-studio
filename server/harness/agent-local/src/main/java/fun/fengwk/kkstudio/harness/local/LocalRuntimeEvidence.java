package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

/** Admission-time probe narrowed by the actual opened session for live controls. */
public record LocalRuntimeEvidence(String runtime, String version, JsonNode probe) {
  public static LocalRuntimeEvidence fromPreparation(String preparation) {
    JsonNode local =
        JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, preparation).path("local");
    return new LocalRuntimeEvidence(
        local.path("settings").path("runtime").asString(),
        local.path("runtimeVersion").asString(),
        local.path("runtimeCapabilities"));
  }

  public static LocalRuntimeEvidence of(String runtime, String version, JsonNode probe) {
    return new LocalRuntimeEvidence(runtime, version, probe);
  }

  public boolean steer(JsonNode session) {
    String kind = probe.path("steer").asString();
    return version != null
        && !version.isBlank()
        && ("supported".equals(kind) || "handshake".equals(kind))
        && session.path("steer").asBoolean(false);
  }

  public boolean answer(JsonNode session) {
    return version != null
        && !version.isBlank()
        && probe.path("answer").asBoolean(false)
        && session.path("answer").asBoolean(false);
  }

  /** Whether a run can wait for the user before running tools. */
  public boolean approvals() {
    return probe.path("approvals").asBoolean(false);
  }

  public boolean compact() {
    return version != null && !version.isBlank() && probe.path("compact").asBoolean(false);
  }

  public boolean nativeAgent() {
    return version != null && !version.isBlank() && probe.path("nativeAgent").asBoolean(false);
  }
}
