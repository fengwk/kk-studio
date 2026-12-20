package fun.fengwk.kkstudio.platform.environment.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

/** {@code POST /api/platform/environments/{environmentId}/skills} 的请求体；具体动作语义由 Daemon 校验。 */
public record EnvironmentSkillsRequestDTO(
    String action,
    @Nullable String repository,
    @Nullable String ref,
    @Nullable String commit,
    @Nullable List<String> names,
    @Nullable List<String> patterns,
    @Nullable Map<String, String> expected) {}
