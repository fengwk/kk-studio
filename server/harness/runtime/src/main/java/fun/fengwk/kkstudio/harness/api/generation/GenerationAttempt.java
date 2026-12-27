package fun.fengwk.kkstudio.harness.api.generation;

import java.util.UUID;

/** 追帧准入只需要当前 generation 的标识、尝试次数和状态。 */
public record GenerationAttempt(UUID generationId, int attempt, GenerationStatus status) {}
