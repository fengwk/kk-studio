package fun.fengwk.kkstudio.platform.environment.registry;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * {@code environment_connection.capability_configuration_problems} 中的一条持久化配置问题事实。
 *
 * <p>连接域持有该值，管理面展示通过 {@code EnvironmentConfigurationProblemDTO} 映射，不由存储 codec 构造展示 DTO。
 */
public record EnvironmentConfigurationProblem(
    String capability, long version, String code, @Nullable String field) {

  public EnvironmentConfigurationProblem {
    Objects.requireNonNull(capability, "capability");
    Objects.requireNonNull(code, "code");
    if (version < 0) {
      throw new IllegalArgumentException("environment configuration problem version must be >= 0");
    }
  }
}
