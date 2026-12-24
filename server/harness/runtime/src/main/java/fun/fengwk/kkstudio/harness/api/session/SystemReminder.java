package fun.fengwk.kkstudio.harness.api.session;

import java.util.Objects;

/** 把运行时提醒包成 USER 消息内容，不赋予系统指令权限。 */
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
}
