package fun.fengwk.kkstudio.platform.harness.thread.command;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;

import java.util.List;
import java.util.Objects;

/**
 * {@link DatabaseTurnResolver} 的只读 live 规划结果。
 *
 * <p>正式 Turn 与 Debug 预览消费的是同一次规划：{@link Planned} 携带的 {@link ModelRequestSpec} 就是运行时冻结进
 * ModelInvocation 的那个 spec，候选 Tool 事实只是同一次解析的结构化投影，因此预览不可能与真实请求漂移。规划本身不写库、不做 CAS、不发 Package、不触发
 * sync。
 *
 * <p>{@link Rejected} 只承载稳定 error code 与供运行期 {@code AssistantError} 使用的自由文本 detail；对外 Debug 投影只使用
 * code， 绝不回显 detail。基础设施与编程异常不经由本类型表达，它们照常向上传播。
 */
public sealed interface LiveTurnPlan permits LiveTurnPlan.Planned, LiveTurnPlan.Rejected {

  /** 规划成功：冻结请求加上仅供结构化投影的候选事实。 */
  record Planned(ModelRequestSpec spec, int contextWindow, List<CandidateTool> candidateTools)
      implements LiveTurnPlan {

    public Planned {
      spec = Objects.requireNonNull(spec, "spec");
      if (contextWindow <= 0) {
        throw new IllegalArgumentException("contextWindow must be positive");
      }
      candidateTools = List.copyOf(Objects.requireNonNull(candidateTools, "candidateTools"));
    }
  }

  /**
   * 规划被确定性拒绝。
   *
   * @param errorCode 稳定错误码，与 {@link DatabaseTurnResolver#REJECTION_CODE} 一致
   * @param detail 自由文本详情：只用于运行期 {@code AssistantError}，绝不进入对外投影
   */
  record Rejected(String errorCode, String detail) implements LiveTurnPlan {

    public Rejected {
      errorCode = Objects.requireNonNull(errorCode, "errorCode");
      detail = Objects.requireNonNull(detail, "detail");
    }
  }

  /**
   * 一个候选 Tool 的模型可见事实。
   *
   * @param name 模型可见工具名
   * @param description 工具描述
   * @param inputSchemaJson 最终 Provider definition 的 input schema 原文
   * @param environmentSupport 与 Environment 的关系
   * @param provenance Contributor 归属身份（{@code contributorId:localName}）
   */
  record CandidateTool(
      String name,
      String description,
      String inputSchemaJson,
      EnvironmentSupport environmentSupport,
      String provenance) {

    public CandidateTool {
      name = Objects.requireNonNull(name, "name");
      description = Objects.requireNonNull(description, "description");
      inputSchemaJson = Objects.requireNonNull(inputSchemaJson, "inputSchemaJson");
      environmentSupport = Objects.requireNonNull(environmentSupport, "environmentSupport");
      provenance = Objects.requireNonNull(provenance, "provenance");
    }
  }
}
