package fun.fengwk.kkstudio.platform.pluginhost.dto;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.util.List;

/**
 * Plugin 认证交互类型：一个封闭的 wire union，当前只有 {@code INTERACTIVE} 与 {@code STATIC_KEY}。
 *
 * <p>管理面不接受任意 Plugin JSON schema。新增认证交互必须先扩展这个 sealed type、共享 DTO 与静态前端，不能从 JAR 下载或执行动态 UI 代码。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
  @JsonSubTypes.Type(value = PluginAuthKindDTO.Interactive.class, name = "INTERACTIVE"),
  @JsonSubTypes.Type(value = PluginAuthKindDTO.StaticKey.class, name = "STATIC_KEY")
})
public sealed interface PluginAuthKindDTO
    permits PluginAuthKindDTO.Interactive, PluginAuthKindDTO.StaticKey {

  /** Interactive login. A provider may require no region and may support browser return. */
  record Interactive(List<String> regionCandidates, boolean automaticCallback)
      implements PluginAuthKindDTO {}

  /**
   * 静态密钥认证：用户通过秘密补丁录入密钥，没有交互式登录、没有 region、没有过期与自动刷新。
   *
   * @param secretField 该 Plugin 唯一声明的秘密字段名
   */
  record StaticKey(String secretField) implements PluginAuthKindDTO {}
}
