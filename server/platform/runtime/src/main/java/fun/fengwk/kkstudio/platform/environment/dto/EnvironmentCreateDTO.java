package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;
import java.util.Map;

/** 创建 Environment 卡片：完整 Daemon 配置必填，名称创建后不可变。 */
@Data
public class EnvironmentCreateDTO {

  /** 必填环境名称（<= 64 字符，无首尾空白或斜杠）。 */
  private String name;

  /** 卡片备注；空白归一化为 null。 */
  private @Nullable String note;

  /** 完整 Daemon 配置，可为空对象。 */
  private EnvironmentDefinitionDTO daemonConfig;

  @JsonProperty(isRequired = OptBoolean.FALSE)
  @JsonSetter(nulls = Nulls.FAIL)
  private List<String> mcpServerIds = List.of();

  @JsonProperty(isRequired = OptBoolean.FALSE)
  @JsonSetter(nulls = Nulls.FAIL)
  private List<String> skillPackageIds = List.of();

  private @Nullable Map<String, SecretUpdate> variables;
}
