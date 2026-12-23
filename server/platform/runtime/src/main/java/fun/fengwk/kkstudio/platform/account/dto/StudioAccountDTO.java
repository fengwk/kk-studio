package fun.fengwk.kkstudio.platform.account.dto;

import java.util.UUID;

public record StudioAccountDTO(UUID id, String username, StudioRole role) {}
