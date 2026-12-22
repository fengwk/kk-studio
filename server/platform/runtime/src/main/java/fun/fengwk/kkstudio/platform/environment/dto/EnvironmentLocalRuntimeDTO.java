package fun.fengwk.kkstudio.platform.environment.dto;

/** 一台 Environment 主机上某个 Local runtime 的当前探测结果。 */
public record EnvironmentLocalRuntimeDTO(
    String runtime,
    String version,
    boolean installed,
    boolean supported,
    boolean nativeAgent,
    String permissionMode) {
  public EnvironmentLocalRuntimeDTO {
    if (runtime == null || runtime.isBlank() || version == null) {
      throw new IllegalArgumentException("Invalid local runtime");
    }
  }
}
