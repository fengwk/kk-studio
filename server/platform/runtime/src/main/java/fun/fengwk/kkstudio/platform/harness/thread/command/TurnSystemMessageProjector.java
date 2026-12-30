package fun.fengwk.kkstudio.platform.harness.thread.command;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.harness.task.SystemSection;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * 请求 system message 的冻结基线生成与增量变化投影。
 *
 * <p>不支持中途 system message 的 provider 使用本轮当前段落；支持的 provider 按 candidate path 重放基线与增量，再加入本轮待提交变化。
 * 段落渲染不依赖 JSON 对象键顺序；预算估算与最终请求使用相同投影，不累积被替换的正文。
 */
final class TurnSystemMessageProjector {

  private TurnSystemMessageProjector() {}

  /**
   * During provider continuation the previous declarations still apply; preserve their guidance.
   */
  static AgentTurnContext alignToolGuidance(EntryPath path, AgentTurnContext context) {
    if (path.requiresSystemBaseline() || !path.latestAssistantContinues()) {
      return context;
    }
    var existing = path.systemContext("builtin").orElse(null);
    if (existing == null) {
      return context;
    }
    var sections = new TreeMap<>(context.systemSections());
    for (var section :
        List.of(SystemSection.HARNESS, SystemSection.RULES, SystemSection.SUBAGENTS)) {
      String key = section.key();
      if (existing.sections().containsKey(key)) {
        sections.put(key, existing.sections().get(key));
      } else {
        sections.remove(key);
      }
    }
    return new AgentTurnContext(context.subagentBindings(), context.toolBindings(), sections);
  }

  /** 生成当前请求的 system 文本列表；待提交变化也计入预算，增量协议保留历史位置。 */
  static List<String> project(
      EntryPath path, AgentTurnContext context, ProviderType providerType, ModelDescriptor model) {
    String currentBaseline =
        new SystemContext(context.systemSections(), List.of(), List.of()).systemInstruction();
    if (path.requiresSystemBaseline()) {
      return List.of(currentBaseline);
    }
    SystemContext existing = path.systemContext().orElse(null);
    if (existing == null) {
      return List.of(currentBaseline);
    }
    boolean incrementalSystemMessages =
        providerType == ProviderType.ANTHROPIC && model.midConversationSystemMessages();
    if (!incrementalSystemMessages) {
      return List.of(currentBaseline);
    }
    SystemContext next =
        new SystemContext(context.systemSections(), existing.tools(), existing.hostedTools());
    String pendingChange = existing.changesTo(next).map(SystemContext::renderChangeText).orElse("");

    List<String> messages = new ArrayList<>();
    for (Entry entry : path.entries()) {
      if (!(entry.payload() instanceof SystemPayload system)) {
        continue;
      }
      if (system.baseline()) {
        messages.clear();
        messages.add(SystemContext.joinSections(system.sections()));
      } else if (!messages.isEmpty()) {
        String changeText = SystemContext.renderChangeText(system);
        if (!changeText.isEmpty()) {
          messages.add(changeText);
        }
      }
    }
    if (!pendingChange.isEmpty()) {
      messages.add(pendingChange);
    }
    return List.copyOf(messages);
  }
}
