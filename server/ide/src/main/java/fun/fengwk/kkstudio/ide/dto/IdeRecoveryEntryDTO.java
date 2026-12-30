package fun.fengwk.kkstudio.ide.dto;

public record IdeRecoveryEntryDTO(
    String key, String version, String createdAt, boolean complete, int documents) {}
