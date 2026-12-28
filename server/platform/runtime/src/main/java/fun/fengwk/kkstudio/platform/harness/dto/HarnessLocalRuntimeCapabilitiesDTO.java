package fun.fengwk.kkstudio.platform.harness.dto;

import org.jspecify.annotations.Nullable;

/** Native runtime features, not permission to perform an operation at the current Thread state. */
public record HarnessLocalRuntimeCapabilitiesDTO(
    String runtime,
    @Nullable String version,
    boolean steer,
    boolean answer,
    boolean approvals,
    boolean compact,
    boolean nativeAgent) {}
