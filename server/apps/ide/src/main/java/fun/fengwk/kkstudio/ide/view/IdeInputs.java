package fun.fengwk.kkstudio.ide.view;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;

import java.util.UUID;

/** IDE 控制面客户端入参校验：字段缺失、形态错误与 CREATE/RESUME 的显式实例/epoch 约束。 */
public final class IdeInputs {

  private IdeInputs() {}

  /** 客户端提交的 bindingEpoch：必填且为正数。 */
  static long requireEpoch(Long value) {
    if (value == null || value <= 0) {
      throw DomainException.validation("environment", "bindingEpoch must be positive");
    }
    return value;
  }

  /**
   * 本节点当前 READY 实例与客户端预期一致时返回该实例。
   *
   * @throws DomainException 预期缺失/非规范形态，或已被其它实例替换
   */
  static String requireCurrentInstance(
      String expectedDaemonInstanceId, String requiredMessage, DaemonConnectionIdentity current) {
    String expected = requireInstance(expectedDaemonInstanceId, requiredMessage);
    if (!expected.equals(current.daemonInstanceId())) {
      throw IdeProtocol.viewGone("environment daemon instance has been replaced");
    }
    return expected;
  }

  private static String requireInstance(String value, String requiredMessage) {
    if (value == null || value.isBlank()) {
      throw DomainException.validation("environment", requiredMessage);
    }
    try {
      return IdeUuids.requireInput(value, "expectedDaemonInstanceId").toString();
    } catch (DomainException error) {
      throw DomainException.validation(
          "environment", "expectedDaemonInstanceId must be a canonical UUID");
    }
  }

  /** 路径字段（Daemon 回执里的目录/workspace）：非空白。 */
  static String requireProtocolPath(String value, String field) {
    if (value == null || value.isBlank()) {
      throw IdeProtocol.protocolFailure("daemon did not return " + field);
    }
    return value;
  }

  /** 客户端提交的 viewId：canonical UUID。 */
  static UUID requireViewId(String value) {
    return IdeUuids.requireInput(value, "viewId");
  }
}
