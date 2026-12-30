package fun.fengwk.kkstudio.ide.dto;

public record IdeRecoveryRequestDTO(
    String chatSpaceId,
    String cursor,
    String key,
    String version,
    int document,
    int offset,
    boolean delete) {}
