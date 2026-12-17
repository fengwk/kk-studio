package fun.fengwk.kkstudio.platform.settings.dto;

import lombok.Data;

import java.util.List;

/** Public Mux connectivity settings. */
@Data
public class SystemSettingsMuxDTO {

  private List<String> stunUrls;
  private Integer daemonUdpPort;
}
