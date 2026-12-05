package fun.fengwk.kkstudio.chatspace.dto;

import java.util.UUID;

public record ChatSpaceAssetDTO(
    UUID id, String name, UUID ownerId, boolean online, boolean sharedInSpace) {}
