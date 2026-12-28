package fun.fengwk.kkstudio.harness.runtime.history;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.history.JsonObjects;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolEditReview;
import fun.fengwk.kkstudio.harness.codec.ToolEditReviewJsonCodec;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 纯运行时模型可见 ToolResult 内容派生工具：从可信内置 {@code edit} 工具成功且携带经校验 {@code editReview} 的 ToolResult 中派生带有权威
 * diff 的内容供模型投影与预算使用。
 *
 * <p>工具身份由冻结工具名（与 frozen {@code ToolBinding} 及 assistant tool call 的名称一致性由调用写入校验保证）决定，绝不读取
 * rendererKey：更换展示键不影响模型输入与预算，非 {@code edit} 工具即使伪造 {@code details.editReview} 或展示键也不被采信。 非成功结果或缺失
 * {@code editReview} 保持原 contents；{@code edit} 工具结果中非法的 {@code editReview} 抛出明确的 {@link
 * IllegalArgumentException}。
 */
public final class ToolResultModelContents {

  private static final String EDIT_REVIEW_FIELD = "editReview";
  private static final ToolEditReviewJsonCodec REVIEW_CODEC = new ToolEditReviewJsonCodec();

  private ToolResultModelContents() {}

  /**
   * 计算指定 ToolResultMessageContent 的模型可见 AgentMessageContent 列表。
   *
   * @param result durable 工具结果消息内容
   * @return 模型可见的不可变 AgentMessageContent 列表
   */
  public static List<AgentMessageContent> contentsOf(ToolResultMessageContent result) {
    Objects.requireNonNull(result, "result");
    if (result.error() || !BuiltinTools.EDIT.equals(result.toolName())) {
      return result.contents();
    }
    JsonNode detailsNode = JsonObjects.parseObject(result.detailsJson(), "detailsJson");
    if (!detailsNode.has(EDIT_REVIEW_FIELD)) {
      return result.contents();
    }
    ToolEditReview review = REVIEW_CODEC.decodeNode(detailsNode.get(EDIT_REVIEW_FIELD));
    List<AgentMessageContent> derived = new ArrayList<>(result.contents().size() + 1);
    derived.addAll(result.contents());
    derived.add(
        new TextMessageContent(
            "\n\nFile: " + review.expectedFile().path() + "\nDiff:\n" + review.diff()));
    return List.copyOf(derived);
  }
}
