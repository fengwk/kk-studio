package fun.fengwk.kkstudio.platform.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Installation-time authentication declaration. */
public sealed interface PluginAuthSpec
    permits PluginAuthSpec.None, PluginAuthSpec.StaticKey, PluginAuthSpec.Interactive {

  /** 决定认证目标的普通配置字段；默认空集合，只有 {@link StaticKey} 声明。 */
  default Set<String> contextFields() {
    return Set.of();
  }

  /** 普通配置字段名的唯一语法，与 {@code valuesSchema} 的属性名约定一致。 */
  Pattern CONFIG_FIELD_SYNTAX = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  /** 无需认证：该 Plugin 不消费凭据。 */
  record None() implements PluginAuthSpec {}

  /**
   * 静态密钥认证：密钥由平台秘密存取提供，没有交互式登录步骤，因此没有过期与自动刷新。
   *
   * @param secretField 必须与 {@link PluginConfigSchema#secrets()} 声明的秘密字段同名
   * @param contextFields 决定认证目标/权限的普通顶层配置字段（可为空集合）；必须是 {@code valuesSchema} 声明的字段，字段值变化使已保存密钥失效
   */
  record StaticKey(String secretField, Set<String> contextFields) implements PluginAuthSpec {

    public StaticKey {
      if (secretField == null || !CONFIG_FIELD_SYNTAX.matcher(secretField).matches()) {
        throw new IllegalArgumentException("secretField must be a schema secret name");
      }
      contextFields = copyContextFields(contextFields);
    }

    @Override
    public Set<String> contextFields() {
      return contextFields;
    }
  }

  /** 规范化 contextFields：非 null、非空名、语法合法、去重且冻结，保持声明顺序。 */
  private static Set<String> copyContextFields(Set<String> contextFields) {
    Objects.requireNonNull(contextFields, "contextFields");
    Set<String> copied = new LinkedHashSet<>();
    for (String field : contextFields) {
      if (field == null || !CONFIG_FIELD_SYNTAX.matcher(field).matches()) {
        throw new IllegalArgumentException("contextFields must be schema property names");
      }
      copied.add(field);
    }
    // 保留声明顺序，使比较与展示顺序确定。
    return Collections.unmodifiableSet(copied);
  }

  /** An interactive provider with optional fixed region choices. */
  record Interactive(List<String> regions, AuthProvider provider) implements PluginAuthSpec {

    public static final int MAX_REGION_CHARS = 64;

    public static final int MAX_REGIONS = 8;

    private static final Pattern REGION_SYNTAX = Pattern.compile("[A-Za-z0-9_-]+");

    public Interactive {
      Objects.requireNonNull(regions, "regions");
      Objects.requireNonNull(provider, "provider");
      if (regions.size() > MAX_REGIONS) {
        throw new IllegalArgumentException(
            "regions must not exceed " + MAX_REGIONS + " candidates");
      }
      List<String> validated = new ArrayList<>(regions.size());
      for (String region : regions) {
        String candidate = requireRegion(region);
        if (validated.contains(candidate)) {
          throw new IllegalArgumentException("regions must not repeat: " + candidate);
        }
        validated.add(candidate);
      }
      regions = List.copyOf(validated);
    }

    /** 给定 region 是否为声明的候选之一；大小写敏感，不做别名或默认回退。 */
    public boolean acceptsRegion(String region) {
      return regions.isEmpty() ? region == null : region != null && regions.contains(region);
    }

    private static String requireRegion(String region) {
      if (region == null) {
        throw new IllegalArgumentException("regions[] must not be null");
      }
      if (region.isBlank() || !region.equals(region.strip())) {
        throw new IllegalArgumentException("regions[] must not be blank or padded");
      }
      if (region.length() > MAX_REGION_CHARS) {
        throw new IllegalArgumentException(
            "regions[] must not exceed " + MAX_REGION_CHARS + " characters");
      }
      if (!REGION_SYNTAX.matcher(region).matches()) {
        throw new IllegalArgumentException("regions[] must match [A-Za-z0-9_-]+");
      }
      return region;
    }
  }
}
