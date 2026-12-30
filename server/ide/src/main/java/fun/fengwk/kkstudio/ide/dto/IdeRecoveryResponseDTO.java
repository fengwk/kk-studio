package fun.fengwk.kkstudio.ide.dto;

import java.util.List;

public record IdeRecoveryResponseDTO(
    List<IdeRecoveryEntryDTO> entries, String cursor, String path, String content, boolean more) {}
