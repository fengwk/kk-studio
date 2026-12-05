package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;

import java.util.ArrayList;

/** Deterministic excerpts from the accepted, shareable history prefix. */
public final class LocalHistoryHandoff {
  private static final int MAX_EXCERPTS = 6;
  private static final int MAX_EXCERPT_CHARS = 600;

  private LocalHistoryHandoff() {}

  public static String summarize(EntryPath prefix) {
    var excerpts = new ArrayList<String>();
    for (Entry entry : prefix.entries().reversed()) {
      if (VisibleHistory.sharedPayload(entry.payload()) instanceof MessagePayload message) {
        var text = new StringBuilder();
        for (var content : message.message().contents()) {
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
          excerpts.add(message.message().role() + ": " + text);
          if (excerpts.size() == MAX_EXCERPTS) {
            break;
          }
        }
      }
    }
    return String.join("\n", excerpts.reversed());
  }

  public static String context(String summary, String absolutePath) {
    return "<handoff_context>\nRecent shared history:\n"
        + escape(summary.isEmpty() ? "No recent shared text messages." : summary)
        + "\nFull history: "
        + escape(absolutePath)
        + "\n</handoff_context>";
  }

  private static String escape(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }
}
