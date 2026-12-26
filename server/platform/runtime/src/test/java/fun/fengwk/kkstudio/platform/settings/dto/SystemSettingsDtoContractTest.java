package fun.fengwk.kkstudio.platform.settings.dto;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/** 系统设置的读写 DTO 不得携带秘密或启动期输入。 */
class SystemSettingsDtoContractTest {

  @Test
  void noDtoCarriesSecretsOrBootstrapInputs() throws Exception {
    List<String> violations = new ArrayList<>();
    List<Class<?>> classes =
        List.of(
            SystemSettingsSectionsDTO.class,
            SystemSettingsDTO.class,
            SystemSettingsUpdateDTO.class,
            SystemSettingsToolDTO.class,
            SystemSettingsToolDTO.PermissionRuleDTO.class,
            SystemSettingsAiRuntimeDTO.class,
            SystemSettingsEnvironmentDTO.class,
            SystemSettingsBackendNetworkDTO.class,
            SystemSettingsStorageMediaDTO.class,
            SystemSettingsMuxDTO.class,
            SystemSettingsAdvancedDTO.class);
    List<String> forbidden =
        List.of(
            "apikey",
            "accesskey",
            "secretkey",
            "bearer",
            "token",
            "instanceid",
            "credential",
            "secret",
            "endpoint",
            "region",
            "bucket",
            "workdir",
            "environmentroot",
            "tempdir",
            "binary",
            "prefix",
            "password",
            "username");
    for (Class<?> dtoClass : classes) {
      for (Field field : allDeclaredFields(dtoClass)) {
        if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
          continue;
        }
        String normalized = field.getName().toLowerCase();
        boolean pluralTokenBudget = normalized.endsWith("tokens");
        for (String forbiddenPart : forbidden) {
          if ("token".equals(forbiddenPart) && pluralTokenBudget) {
            // compactionKeepRecentTokens 是 token 预算计数，不是秘密 token。
            continue;
          }
          if (normalized.contains(forbiddenPart)) {
            violations.add(dtoClass.getSimpleName() + "." + field.getName());
          }
        }
      }
    }
    assertTrue(
        violations.isEmpty(), "DTOs must not expose secrets or bootstrap inputs: " + violations);
  }

  private static List<Field> allDeclaredFields(Class<?> type) {
    List<Field> fields = new ArrayList<>();
    Class<?> cursor = type;
    while (cursor != null && cursor != Object.class) {
      for (Field field : cursor.getDeclaredFields()) {
        fields.add(field);
      }
      cursor = cursor.getSuperclass();
    }
    return fields;
  }
}
