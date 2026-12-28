package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryBodyMessages;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;

import java.util.ArrayList;
import java.util.List;

/** Deterministic excerpts from the accepted, shareable history prefix. */
public final class LocalHistoryHandoff {
  private static final int MAX_EXCERPTS = 6;
  private static final int MAX_EXCERPT_CHARS = 600;

  private LocalHistoryHandoff() {}

  public static String summarize(EntryPath prefix) {
    var excerpts = new ArrayList<String>();
    List<Entry> entries = prefix.entries();
    outer:
    for (int i = entries.size() - 1; i >= 0; i--) {
      var messages = new ArrayList<AgentMessage>();
      AgentMessage single = shared(entries.get(i));
      if (single != null) {
        messages.add(single);
      }
      messages.addAll(HistoryBodyMessages.sharedBodyMessages(entries, i));
      for (AgentMessage message : messages.reversed()) {
        var text = new StringBuilder();
        for (var content : message.contents()) {
          if (content instanceof TextMessageContent part && !part.text().isBlank()) {
            if (!text.isEmpty()) {
              text.append(' ');
            }
            int end = Math.min(part.text().length(), MAX_EXCERPT_CHARS - text.length());
            if (end > 0 && Character.isHighSurrogate(part.text().charAt(end - 1))) {
              end--;
            }
            text.append(part.text(), 0, end);
            if (end < part.text().length() || text.length() == MAX_EXCERPT_CHARS) {
              break;
            }
          }
        }
        if (!text.isEmpty()) {
          excerpts.add(message.role() + ": " + text);
          if (excerpts.size() == MAX_EXCERPTS) {
            break outer;
          }
        }
      }
    }
    return String.join("\n", excerpts.reversed());
  }

  /** 任务通知按模型输入的同一文本计入历史。 */
  private static AgentMessage shared(Entry entry) {
    var payload = VisibleHistory.sharedPayload(entry.payload());
    if (payload instanceof MessagePayload message) {
      return message.message();
    }
    return payload instanceof NotificationPayload notification
        ? AgentMessage.user(NotificationText.modelInput(notification))
        : null;
  }

  public static String context(String summary) {
    return "<handoff_context>\nRecent shared history:\n"
        + escape(summary.isEmpty() ? "No recent shared text messages." : summary)
        + "\n</handoff_context>";
  }

  private static String escape(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }
}
