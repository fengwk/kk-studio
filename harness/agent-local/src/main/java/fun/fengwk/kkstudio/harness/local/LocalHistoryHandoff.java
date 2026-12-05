package fun.fengwk.kkstudio.harness.local;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Builds a bounded, share-safe history handoff for a Local execution. */
public final class LocalHistoryHandoff {
  private static final int MAX_ENTRIES = 64;
  private static final int MAX_MESSAGE_CHARS = 4_000;
  private static final int MAX_MARKDOWN_CHARS = 32_000;
  private static final int MAX_SUMMARY_CHARS = 600;
  private static final int SUMMARY_MESSAGES = 3;

  private LocalHistoryHandoff() {}

  /**
   * Projects only the accepted root-to-head prefix into portable markdown. The cwd must be
   * absolute; forward slashes are used for the returned path on both Unix and Windows.
   */
  public static Result create(
      EntryPath path,
      UUID acceptedHeadEntryId,
      String acceptedCwd,
      UUID environmentId,
      UUID turnId) {
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(acceptedHeadEntryId, "acceptedHeadEntryId");
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(turnId, "turnId");
    String absoluteCwd = absolutePortablePath(acceptedCwd);

    List<Entry> entries = path.entries();
    int headIndex = -1;
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(acceptedHeadEntryId)) {
        headIndex = i;
        break;
      }
    }
    if (headIndex < 0) {
      throw new IllegalArgumentException("accepted head must be present in the entry path");
    }

    String filePath =
        absoluteCwd
            + (absoluteCwd.endsWith("/") ? "" : "/")
            + ".kk-studio/temp/"
            + environmentId
            + "/"
            + turnId
            + "/history.md";
    int firstIndex = Math.max(0, headIndex - MAX_ENTRIES + 1);
    StringBuilder markdown = new StringBuilder("# Shared conversation history\n\n");
    if (firstIndex > 0) {
      markdown.append("_Earlier history omitted for size._\n\n");
    }

    List<String> recent = new ArrayList<>(SUMMARY_MESSAGES);
    for (int i = firstIndex; i <= headIndex; i++) {
      Entry entry = entries.get(i);
      var shared = VisibleHistory.sharedPayload(entry.payload());
      if (!(shared instanceof MessagePayload message)) {
        continue;
      }
      String text = sharedText(message);
      if (text.isBlank()) {
        continue;
      }
      String role = roleName(message.message().role());
      String excerpt = truncate(text, MAX_MESSAGE_CHARS);
      String section = "## " + role + "\n\n" + excerpt + "\n\n";
      if (markdown.length() + section.length() > MAX_MARKDOWN_CHARS) {
        String omitted = "_Remaining history omitted for size._\n";
        if (markdown.length() + omitted.length() <= MAX_MARKDOWN_CHARS) {
          markdown.append(omitted);
        }
        break;
      }
      markdown.append(section);
      recent.add(role + ": " + truncate(text, MAX_SUMMARY_CHARS));
      if (recent.size() > SUMMARY_MESSAGES) {
        recent.removeFirst();
      }
    }

    String summary =
        recent.isEmpty() ? "No recent shared text messages." : String.join(" | ", recent);
    String context =
        "<handoff_context>\n"
            + "Recent shared history: "
            + summary
            + "\nFull history: "
            + filePath
            + "\n</handoff_context>";
    return new Result(filePath, markdown.toString(), context);
  }

  private static String sharedText(MessagePayload message) {
    StringBuilder text = new StringBuilder();
    for (var content : message.message().contents()) {
      if (content instanceof TextMessageContent value) {
        if (!text.isEmpty()) {
          text.append('\n');
        }
        text.append(value.text());
      }
    }
    return text.toString();
  }

  private static String roleName(AgentMessageRole role) {
    return switch (role) {
      case USER -> "User";
      case ASSISTANT -> "Assistant";
      case TOOL -> "Tool";
      default -> "Other";
    };
  }

  private static String absolutePortablePath(String cwd) {
    Objects.requireNonNull(cwd, "acceptedCwd");
    String portable = cwd.replace('\\', '/');
    boolean unixAbsolute = portable.startsWith("/");
    boolean windowsAbsolute = portable.matches("^[A-Za-z]:/.*");
    if (!unixAbsolute && !windowsAbsolute) {
      throw new IllegalArgumentException("accepted cwd must be an absolute path");
    }
    int end = portable.length();
    while (end > 1 && portable.charAt(end - 1) == '/') {
      end--;
    }
    if (windowsAbsolute && end == 2) {
      return portable.substring(0, end) + "/";
    }
    return portable.substring(0, end);
  }

  private static String truncate(String text, int maximum) {
    if (text.length() <= maximum) {
      return text;
    }
    int end = maximum;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end) + "…";
  }

  /** Portable destination path, bounded markdown, and the short prompt handoff. */
  public record Result(String path, String markdown, String context) {}
}
