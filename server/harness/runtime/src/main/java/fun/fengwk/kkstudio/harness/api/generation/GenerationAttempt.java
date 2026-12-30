package fun.fengwk.kkstudio.harness.api.generation;

/** 追帧准入只需要当前 generation 的标识、尝试次数和状态。 */
public record GenerationAttempt(Long generationId, int attempt, GenerationStatus status) {}
