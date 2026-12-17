package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.OptBoolean;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 已安装的语言服务器命令、文件扩展名与项目根标记，不负责安装或探测程序。 */
@Data
public class DaemonLspServerConfiguration {
  @JsonProperty(isRequired = OptBoolean.FALSE)
  private boolean enabled = true;

  private List<String> command;
  private @Nullable List<String> extensions;
  private @Nullable List<String> rootMarkers;
  private @Nullable List<String> firstMatchMarkers;

  @JsonProperty(isRequired = OptBoolean.FALSE)
  private Map<String, String> env = new LinkedHashMap<>();
}
