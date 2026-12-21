package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;

/**
 * 运行时注入的上下文切换提醒：durable USER 消息，正文精确包在 {@code <system-reminder>} 定界符中。
 *
 * <p>系统指令只由每次请求的 systemInstruction 承载，会话中不存在 SYSTEM 角色。内部 steering（如 task max turns） 以该 USER
 * 形态进入持久历史，模型与前端都能看到它是一次注入的 上下文提醒，而不是用户发言。
 */
public final class SystemReminder {

  private static final String OPEN_TAG = "<system-reminder>";
  private static final String CLOSE_TAG = "</system-reminder>";

  private SystemReminder() {}

  /** 用定界符包裹提醒正文。 */
  public static String wrap(String text) {
    Objects.requireNonNull(text, "text");
    if (text.isBlank()) {
      throw new IllegalArgumentException("reminder text must not be blank");
    }
    return OPEN_TAG + "\n" + text + "\n" + CLOSE_TAG;
  }

  /**
   * 判断一段文本是否以提醒定界符开始。
   *
   * <p>这是前缀判定：拼接型内容（例如 one-shot 把可信 system 文本包成前导提醒段再附加调用方内容）只有前导段是提醒。
   */
  public static boolean isReminderText(String text) {
    return text != null && text.startsWith(OPEN_TAG + "\n");
  }
}
