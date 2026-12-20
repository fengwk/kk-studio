package fun.fengwk.kkstudio.platform.environment.dto;

/** Read-only native inventory query: explicit absolute cwd and one inventory kind. */
public record LocalRuntimeInventoryRequestDTO(String cwd, String kind) {}
