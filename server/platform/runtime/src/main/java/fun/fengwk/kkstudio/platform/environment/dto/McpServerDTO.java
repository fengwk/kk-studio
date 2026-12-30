package fun.fengwk.kkstudio.platform.environment.dto;

import java.util.Map;

public record McpServerDTO(
    String id,
    String name,
    McpServerConfigDTO config,
    Map<String, Boolean> secretConfigured,
    Long version) {}
