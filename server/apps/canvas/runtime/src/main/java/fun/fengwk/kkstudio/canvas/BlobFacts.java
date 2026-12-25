package fun.fengwk.kkstudio.canvas;

/** 冻结 manifest 与输出校验所需的最小不可变 Blob facts。 */
public record BlobFacts(
    String mediaType, long sizeBytes, Long width, Long height, Long durationMs) {}
