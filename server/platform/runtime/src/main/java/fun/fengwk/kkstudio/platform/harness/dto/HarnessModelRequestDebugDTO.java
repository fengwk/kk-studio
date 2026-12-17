package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;

import java.time.Instant;
import java.util.List;

/** Thread Debug 的只读请求摘要。配置所有者身份来自当前开放回合的冻结事实。 */
@Data
public class HarnessModelRequestDebugDTO {

  /** 视图判别符：恒为 {@code NEXT_REQUEST_PREVIEW}，表示这是现算预览而不是历史实际请求。 */
  private Kind kind;

  /** 预览生成时间。 */
  private Instant generatedAt;

  /** 本次预览使用的 branch model 选择。 */
  private HarnessModelSelectionDTO model;

  /** branch 当前选择的 Environment 名；未选择时为 null（required-nullable）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String environmentName;

  /** 当前读取不公开私有指令正文。 */
  private String systemInstruction;

  /** 本次请求进入模型工具面的 Tool，按 Agent 配置顺序。 */
  private List<ToolDTO> tools;

  /** 本次请求的 subagent allowlist。 */
  private List<SubagentDTO> subagents;

  /** Provider cache control 事实。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable CacheControlDTO cacheControl;

  /** planning 失败的稳定错误码；成功时为 null（required-nullable）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String planningError;

  /** 当前读取不公开冻结的 Provider 请求。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable FrozenInvocationDTO frozenInvocation;

  /** 仅配置所有者可见的结构摘要；不带消息正文或原生诊断。 */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable JsonNode historySummary;

  /** 候选 Tool 的模型可见 definition 事实。 */
  @Data
  public static class ToolDTO {

    /** 模型可见工具名。 */
    private String name;

    /** 工具描述。 */
    private String description;

    /** 工具最终 Provider definition 的 input schema。 */
    private JsonNode inputSchema;

    /** Tool 与 Environment 的关系，与 Tool catalog 共用同一个枚举。 */
    private EnvironmentSupport environmentSupport;

    /** Contributor 归属身份（{@code contributorId:localName}）。 */
    private String provenance;
  }

  /**
   * subagent allowlist 元素：binding 事实（name/description）与目标 Agent 当前配置声明（tools/skills/subagents）。
   *
   * <p>配置来自目标 Agent definition 的 canonical config，只陈述该 Agent 自己声明的能力，不递归展开其 {@code subagents}
   * 指向的下一层 Agent，也不承载任何 credential。它描述的是配置声明，而不是尚未发生的一次子调用请求体。
   */
  @Data
  public static class SubagentDTO {

    /** 可被 {@code task} 委派的 Agent 名。 */
    private String name;

    /** 被委派 Agent 的展示描述。 */
    private String description;

    /** 目标 Agent 配置声明的模型可见 tool name，按声明顺序。 */
    private List<String> tools;

    /** 目标 Agent 配置声明的技能名称，按声明顺序。 */
    private List<String> skills;

    /** 目标 Agent 配置声明的 subagent 短名，按声明顺序；不递归展开。 */
    private List<String> subagents;

    /** 目标 Agent 配置声明的 canonical config JSON（AgentConfigCodec 编码），不含任何凭据。 */
    private JsonNode configuration;
  }

  /** Provider cache control 事实，与冻结的 {@code ProviderCacheControl} 一一对应。 */
  @Data
  public static class CacheControlDTO {

    /** 留存档位，取 {@code NONE / SHORT / LONG}。 */
    private PromptCacheRetention retention;

    /** 稳定缓存前缀标识（session UUID 文本）；{@code retention = NONE} 时为 null（required-nullable）。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private @Nullable String key;
  }

  /** 活动 Builtin generation 的冻结请求。 */
  @Data
  public static class FrozenInvocationDTO {

    /** 视图判别符：恒为 {@code FROZEN_INVOCATION}。 */
    private FrozenKind kind;

    /** Builtin generation 的稳定身份（canonical UUID string）。 */
    private String generationId;

    /** 冻结请求所属 generation 的 attempt。 */
    private Integer attempt;

    /** 由冻结 ModelRequestSpec 与 request head 物化的 canonical ProviderRequest JSON。 */
    private String requestJson;

    /** 冻结请求视图判别符。 */
    public enum FrozenKind {
      FROZEN_INVOCATION
    }
  }

  /** 顶层调试视图判别符。 */
  public enum Kind {
    NEXT_REQUEST_PREVIEW
  }
}
