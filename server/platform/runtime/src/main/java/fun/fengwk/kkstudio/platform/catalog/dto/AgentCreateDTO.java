package fun.fengwk.kkstudio.platform.catalog.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/** {@code POST /api/platform/agents} 的请求体。 */
@Data
@EqualsAndHashCode(callSuper = true)
public class AgentCreateDTO extends AgentEditablePropertiesDTO {
  private String name;

  /** 只有新建时允许省略权限；更新必须显式提交，避免重新授予已关闭的 READ。 */
  @Override
  @JsonProperty(isRequired = OptBoolean.FALSE)
  @JsonSetter(nulls = Nulls.FAIL)
  public void setCliPermissions(List<String> permissions) {
    super.setCliPermissions(permissions);
  }
}
