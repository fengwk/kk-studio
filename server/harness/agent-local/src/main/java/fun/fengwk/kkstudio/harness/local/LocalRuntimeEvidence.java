package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

/** Admission-time probe narrowed by the actual opened session for live controls. */
public record LocalRuntimeEvidence(String runtime, String version, JsonNode probe) {
  public static LocalRuntimeEvidence from(LocalTurnStore.Binding binding) {
    JsonNode preparation = HarnessJson.STRICT_DECIMAL.readTree(binding.preparation());
    JsonNode local = preparation.path("local");
    return new LocalRuntimeEvidence(
        binding.runtime(),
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

  public boolean compact(JsonNode session) {
    return version != null
        && !version.isBlank()
        && probe.path("compact").asBoolean(false)
        && (session == null || session.path("compact").asBoolean(false));
  }

  public boolean nativeAgent() {
    return version != null && !version.isBlank() && probe.path("nativeAgent").asBoolean(false);
  }
}
