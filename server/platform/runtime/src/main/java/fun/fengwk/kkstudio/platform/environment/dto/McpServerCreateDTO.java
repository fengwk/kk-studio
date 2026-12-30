package fun.fengwk.kkstudio.platform.environment.dto;

import org.jspecify.annotations.Nullable;

public record McpServerCreateDTO(
    String name, McpServerConfigDTO config, @Nullable McpSecretUpdateDTO secretPatch) {}
