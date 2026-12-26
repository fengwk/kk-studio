package fun.fengwk.kkstudio.plugin.opencli;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpSupport;

import java.util.Objects;

/**
 * OpenCLI 插件私有配置值对象。
 *
 * <p>Hub 运行参数的默认值唯一来源是 {@link OpenCliPlugin#CONFIGURATION_SCHEMA}。私有身份 {@code instanceId}
 * 属于受保护秘密字段，不进入本模型。
 */
record OpenCliSettings(
    boolean enabled,
    String baseUrl,
    long connectTimeoutMillis,
    long requestTimeoutMillis,
    long longPollTimeoutMillis) {

  private static final ObjectMapper STRICT_MAPPER =
      PluginHttpSupport.strictJson(
          JsonMapper.builder()
              .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
              .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
              .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
              .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
              .build());

  OpenCliSettings {
    baseUrl = OpenCliSettingsValidation.requireHttpOrigin(baseUrl, "baseUrl");
    if (enabled && baseUrl == null) {
      throw new IllegalArgumentException("baseUrl is required when opencli is enabled");
    }
    OpenCliSettingsValidation.requireBounded(
        connectTimeoutMillis, 1L, 2L * 60 * 1000, "connectTimeoutMillis");
    OpenCliSettingsValidation.requireBounded(
        requestTimeoutMillis, 1_000L, 30L * 60 * 1000, "requestTimeoutMillis");
    OpenCliSettingsValidation.requireBounded(
        longPollTimeoutMillis, 121_000L, 10L * 60 * 1000, "longPollTimeoutMillis");
  }

  static OpenCliSettings parse(String valuesJson) {
    if (valuesJson == null || valuesJson.isBlank()) {
      throw new IllegalArgumentException(
          "Invalid OpenCLI plugin configuration: malformed configuration payload");
    }
    try {
      return Objects.requireNonNull(STRICT_MAPPER.readValue(valuesJson, OpenCliSettings.class));
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "Invalid OpenCLI plugin configuration: malformed configuration payload");
    }
  }
}
