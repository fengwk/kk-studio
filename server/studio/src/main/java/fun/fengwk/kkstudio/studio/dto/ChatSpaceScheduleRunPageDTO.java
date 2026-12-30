package fun.fengwk.kkstudio.studio.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

public record ChatSpaceScheduleRunPageDTO(
    List<ChatSpaceScheduleRunDTO> items, @Nullable String olderCursor) {}
