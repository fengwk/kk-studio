package fun.fengwk.kkstudio.harness.api.command;

import fun.fengwk.kkstudio.harness.api.entry.CanonicalNames;

/**
 * command payload 与 wire codec 共用的 canonical 名称校验入口。
 *
 * <p>规则本身只在 {@link CanonicalNames} 实现，本类只做入参适配。
 */
public final class CommandValueValidation {

  private CommandValueValidation() {}

  public static String requireCanonicalName(String value, String field) {
    return CanonicalNames.requireName(value, field);
  }
}
