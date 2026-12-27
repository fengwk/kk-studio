package fun.fengwk.kkstudio.platform.environment.dto;

import lombok.Data;
import org.jspecify.annotations.Nullable;

/** 管理面卡片展示的去敏配置问题视图；持久化与连接域值使用 {@code registry.EnvironmentConfigurationProblem}，展示映射在服务层完成。 */
@Data
public class EnvironmentConfigurationProblemDTO {
  private String capability;
  private Long version;
  private String code;
  private @Nullable String field;
}
