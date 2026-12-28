package fun.fengwk.kkstudio.platform.plugin;

import fun.fengwk.kkstudio.common.json.JsonValues;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;

/**
 * Plugin 交还 Platform 的凭据材料：认证策略种类 + 路由元数据 + opaque 秘密 JSON。
 *
 * <p>只存在两种真实形态，绝不接受混合三元组，也不靠 {@code region} 反推种类：
 *
 * <ul>
 *   <li>{@link PluginCredentialKind#DEEP_LINK} 交互凭据：{@code region}、{@code expiresAt}、{@code
 *       nextRefreshAt} 全部存在；
 *   <li>{@link PluginCredentialKind#STATIC_KEY} 静态密钥：三者全部为 {@code null}，没有 region、过期或自动刷新。
 * </ul>
 *
 * <p>{@code payloadJson} 是 Plugin 自己的秘密载荷（例如 access token 与 client 标识的 JSON），Platform
 * 将其与普通配置隔离存储，不提供加密保证，不解析、不投影、不写日志；{@link #toString()} 有意省略它，避免任何偶然日志泄漏。
 *
 * @param kind 认证策略种类，决定生命周期组合与刷新策略
 * @param region 交互凭据的路由区域；静态密钥为 null
 * @param expiresAt access token 失效时刻（本地时限，不是身份事实）；静态密钥为 null
 * @param nextRefreshAt 下一次自动刷新时刻，由 Plugin 按自己的刷新公式给出；静态密钥为 null
 * @param payloadJson 秘密载荷 JSON 对象文本；由 {@link PluginCredentialStore} 隔离存储
 */
public record PluginCredentialMaterial(
    PluginCredentialKind kind,
    String region,
    Instant expiresAt,
    Instant nextRefreshAt,
    String payloadJson) {

  /** 单个秘密载荷的 UTF-8 字节上限；超出即拒绝，限制存储与解析开销。 */
  public static final int MAX_PAYLOAD_UTF8_BYTES = 64 * 1024;

  public PluginCredentialMaterial {
    Objects.requireNonNull(kind, "kind");
    if (kind == PluginCredentialKind.STATIC_KEY) {
      if (region != null || expiresAt != null || nextRefreshAt != null) {
        throw new IllegalArgumentException(
            "static key material must not carry region, expiresAt or nextRefreshAt");
      }
    } else {
      if (region == null || expiresAt == null || nextRefreshAt == null) {
        throw new IllegalArgumentException(
            "deep link material must carry region, expiresAt and nextRefreshAt together");
      }
      if (region.isBlank() || !region.equals(region.strip()) || region.length() > 64) {
        throw new IllegalArgumentException(
            "region must not be blank, padded or over 64 characters");
      }
    }
    if (payloadJson == null || payloadJson.isBlank()) {
      throw new IllegalArgumentException("payloadJson must not be blank");
    }
    if (payloadJson.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_UTF8_BYTES) {
      throw new IllegalArgumentException(
          "payloadJson must not exceed " + MAX_PAYLOAD_UTF8_BYTES + " UTF-8 bytes");
    }
    JsonValues.requireJsonObject(payloadJson, "payloadJson");
  }

  /** 该材料是否为交互凭据（由认证策略种类决定，而非 region 是否非空）。 */
  public boolean interactive() {
    return kind == PluginCredentialKind.DEEP_LINK;
  }

  /** 凭据是否可用于指定 region 的交互登录或刷新：DeepLink 策略、region 与目标一致且属于声明候选、未过期且下次刷新时刻未早于 {@code now}。 */
  public boolean usable(PluginAuthSpec authSpec, String expectedRegion, Instant now) {
    Objects.requireNonNull(authSpec, "authSpec");
    Objects.requireNonNull(now, "now");
    if (!(authSpec instanceof PluginAuthSpec.DeepLink deepLink)
        || kind != PluginCredentialKind.DEEP_LINK
        || !region.equals(expectedRegion)
        || !deepLink.acceptsRegion(region)) {
      return false;
    }
    return expiresAt.isAfter(now) && !nextRefreshAt.isBefore(now);
  }

  @Override
  public String toString() {
    return "PluginCredentialMaterial[kind="
        + kind
        + ", region="
        + region
        + ", expiresAt="
        + expiresAt
        + ", nextRefreshAt="
        + nextRefreshAt
        + ", payload="
        + "<redacted>"
        + "]";
  }
}
