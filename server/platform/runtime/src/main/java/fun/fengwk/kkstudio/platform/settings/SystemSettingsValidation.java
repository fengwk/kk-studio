package fun.fengwk.kkstudio.platform.settings;

import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionPathPattern;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;

/**
 * {@link SystemSettings} 各 section 共享的字段级校验工具。
 *
 * <p>独立于 {@code SystemSettings} 顶层类，避免「嵌套 record 的 {@code DEFAULT} 常量在构造时调用外层静态方法」导致 {@code
 * SystemSettings} 与嵌套 record 之间循环类初始化：Jackson 或其他代码先触发嵌套 record 类初始化时，外层静态方法 的调用会重新进入 {@code
 * SystemSettings.<clinit>}，从而产生空引用。本类只持有无状态静态方法，无初始化依赖。
 */
final class SystemSettingsValidation {

  private SystemSettingsValidation() {}

  /**
   * 校验单条 permission path pattern：必须能被 runtime 的 {@link PermissionPathPattern} 编译，且不得是 negation
   * （{@code !} 前缀）、comment-only、空白或无效形态；转义后的 literal（{@code \!} / {@code \#}）放行，语义交给匹配器。
   */
  static void requireValidPattern(String pattern) {
    if (pattern == null) {
      throw new IllegalArgumentException("tool.permission pattern must not be null");
    }
    if (!pattern.equals(pattern.strip())) {
      throw new IllegalArgumentException(
          "tool.permission pattern must not contain surrounding whitespace");
    }
    PermissionPathPattern.validate(pattern);
  }

  /** RFC 7064 uses an opaque URI with a host and optional port, not a URL with a path. */
  static void requireStunUrl(String value) {
    if (value != null
        && value.getBytes(StandardCharsets.UTF_8).length
            > ControlProtocolValidator.MAX_STUN_URL_BYTES) {
      throw new IllegalArgumentException(
          "mux.stunUrls entries must not exceed "
              + ControlProtocolValidator.MAX_STUN_URL_BYTES
              + " UTF-8 bytes");
    }
    if (value != null) {
      try {
        URI uri = new URI(value);
        if (uri.isOpaque()
            && ("stun".equalsIgnoreCase(uri.getScheme())
                || "stuns".equalsIgnoreCase(uri.getScheme()))
            && uri.getRawFragment() == null) {
          URI server = new URI("//" + uri.getRawSchemeSpecificPart()).parseServerAuthority();
          if (server.getHost() != null
              && server.getRawUserInfo() == null
              && server.getRawPath().isEmpty()
              && server.getRawQuery() == null
              && !server.getRawAuthority().endsWith(":")
              && server.getPort() != 0
              && server.getPort() <= 65535) {
            return;
          }
        }
      } catch (URISyntaxException ignored) {
        // Do not echo the supplied value in the validation error.
      }
    }
    throw new IllegalArgumentException("mux.stunUrls entries must be valid stun: or stuns: URIs");
  }

  /** 单位由调用点的字段名表达（{@code ...Millis} / {@code ...Seconds}），检查本身与单位无关。 */
  static void requirePositive(long value, String field) {
    if (value <= 0) {
      throw new IllegalArgumentException(field + " must be positive");
    }
  }

  static void requireNonNegativeInt(int value, String field) {
    if (value < 0) {
      throw new IllegalArgumentException(field + " must not be negative");
    }
  }

  static void requireAtLeast(int value, int minimum, String field) {
    if (value < minimum) {
      throw new IllegalArgumentException(field + " must be at least " + minimum);
    }
  }

  static void requireBounded(int value, int minimum, int maximum, String field) {
    if (value < minimum || value > maximum) {
      throw new IllegalArgumentException(field + " must be between " + minimum + " and " + maximum);
    }
  }
}
