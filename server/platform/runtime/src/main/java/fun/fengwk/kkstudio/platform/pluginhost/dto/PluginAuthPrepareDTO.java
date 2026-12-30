package fun.fengwk.kkstudio.platform.pluginhost.dto;

import lombok.Data;
import lombok.ToString;

/** Login URL and opaque management handle for the same attempt. No server-only verifier. */
@Data
public class PluginAuthPrepareDTO {

  /** 本次 pending attempt 的一次性句柄：complete 必须原样带上，且只能成功消费一次。该句柄不进入 {@code toString}。 */
  @ToString.Exclude private String authAttemptId;

  /** Plugin 固定公开 origin 上的登录地址。 */
  @ToString.Exclude private String loginUrl;
}
