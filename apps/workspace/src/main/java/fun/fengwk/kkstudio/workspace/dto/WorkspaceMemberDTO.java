package fun.fengwk.kkstudio.workspace.dto;

import java.util.UUID;

public record WorkspaceMemberDTO(UUID userId, String username, boolean enabled) {}
