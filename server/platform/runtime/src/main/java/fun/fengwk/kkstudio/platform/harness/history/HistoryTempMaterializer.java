package fun.fengwk.kkstudio.platform.harness.history;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryBodyMessages;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Publishes only the Markdown projection, never the raw Harness ledger. */
@Component
public class HistoryTempMaterializer {
  // HarnessRuntime 通过本地启动准备依赖历史物化，发布器通过文件授权和 Daemon 依赖历史导出。
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final ObjectProvider<ExecutionTempPublisher> temp;

  public HistoryTempMaterializer(
      ObjectProvider<HarnessRuntime> runtimes, ObjectProvider<ExecutionTempPublisher> temp) {
    this.runtimes = runtimes;
    this.temp = temp;
  }

  /**
   * Writes the source Session's immutable prefix at the cut into the target directory. A child
   * execution keeps history in its private Session while the target belongs to the public root.
   */
  public Publication publishHandoff(
      Long sourceSession, TempExecutionTarget target, Long cutEntryId) {
    var path = runtimes.getObject().getSessionEntryPath(sourceSession, cutEntryId);
    return publish(target, "history.md", List.of(new Section("Conversation", path.entries())));
  }

  /** Call only with fixed cuts whose source read access has already been checked. */
  public Publication publish(TempExecutionTarget execution, String name, List<Section> sections) {
    return temp.getObject().publish(execution, name, render(sections));
  }

  public record Section(String title, List<Entry> entries) {
    public Section {
      entries = List.copyOf(entries);
    }
  }

  /** Shared Markdown projection of authorized, fixed history cuts. */
  public static byte[] render(List<Section> sections) {
    var output = new StringBuilder("# Session history\n");
    for (Section section : sections) {
      output.append("\n## ").append(section.title()).append('\n');
      List<Entry> entries = section.entries();
      for (int i = 0; i < entries.size(); i++) {
        Entry entry = entries.get(i);
        for (AgentMessage body : HistoryBodyMessages.sharedBodyMessages(entries, i)) {
          appendMessage(output, body);
        }
        var payload = VisibleHistory.sharedPayload(entry.payload());
        if (payload instanceof MessagePayload message) {
          appendMessage(output, message.message());
        } else if (payload instanceof AssistantAbortedPayload aborted) {
          appendMessage(output, aborted.message());
        } else if (payload instanceof NotificationPayload notification) {
          appendMessage(output, AgentMessage.user(NotificationText.modelInput(notification)));
        } else if (payload instanceof CompactionPayload compaction) {
          output.append("\n### Summary\n\n").append(compaction.summaryText()).append("\n\n");
        }
      }
    }
    return output.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void appendMessage(StringBuilder output, AgentMessage message) {
    output.append("\n### ").append(message.role()).append("\n\n");
    for (var content : message.contents()) {
      if (content instanceof TextMessageContent text) {
        output.append(text.text()).append("\n\n");
      } else if (content instanceof ToolCallMessageContent call) {
        output
            .append("Tool: ")
            .append(call.toolName())
            .append("\n\n")
            .append(call.argumentsJson())
            .append("\n\n");
      } else if (content instanceof ToolResultMessageContent tool) {
        for (var nested : tool.contents()) {
          if (nested instanceof TextMessageContent text) {
            output.append(text.text()).append("\n\n");
          }
        }
      }
    }
  }
}
