package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

public record ChatSpaceSessionCreatedDTO(
    UUID sessionId, UUID threadId, String treeVersion, @Nullable UUID initialCommandId) {}
