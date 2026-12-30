package fun.fengwk.kkstudio.platform.environment.dto;

import org.jspecify.annotations.Nullable;

public record McpServerUpdateDTO(
    Long expectedVersion,
    String name,
    McpServerConfigDTO config,
    @Nullable McpSecretUpdateDTO secretPatch) {}
