package fun.fengwk.kkstudio.chatspace.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

public record ChatSpaceScheduleRunPageDTO(
    List<ChatSpaceScheduleRunDTO> items, @Nullable String olderCursor) {}
