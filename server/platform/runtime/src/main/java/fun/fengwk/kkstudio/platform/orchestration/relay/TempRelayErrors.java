package fun.fengwk.kkstudio.platform.orchestration.relay;

import fun.fengwk.kkstudio.common.error.DomainException;

final class TempRelayErrors {
  private TempRelayErrors() {}

  static DomainException admissionFailure(RelayTarget.AdmissionFailure failure) {
    return switch (failure) {
      case TARGET_CHANGED -> DomainException.conflict(
          "TARGET_CHANGED", "The target Daemon route changed");
      case TARGET_UNAVAILABLE -> offline();
      case UNAUTHORIZED -> DomainException.forbidden(
          "TEMP_RELAY_DENIED", "Temp relay is not allowed for this target");
    };
  }

  static DomainException offline() {
    return DomainException.unavailable("ENVIRONMENT_OFFLINE", "Target Environment is offline");
  }
}
