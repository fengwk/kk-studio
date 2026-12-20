package fun.fengwk.kkstudio.harness.contributor.builtin.subagent;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;

import java.util.Map;

/** Task Tool 文案与参数 schema 的严格 classpath prompt 入口。 */
public final class SubagentPrompts {

  private static final String TOOLS = "fun/fengwk/kkstudio/harness/prompts/tools/";
  private static final SchemaJsonCodec CODEC = new SchemaJsonCodec();

  private SubagentPrompts() {}

  /** task Tool 描述：不携带 Parameters 段，字段说明由 schema 提供。 */
  public static String taskToolDescription() {
    return PromptRenderer.render(TOOLS + "task.md", Map.of());
  }

  /** task 参数 schema：稳定声明运行期 policy 默认值语义，不嵌入具体配置快照。 */
  public static InputSchema taskInputSchema() {
    return CODEC.decode(PromptRenderer.read(TOOLS + "task.schema.json"));
  }
}
