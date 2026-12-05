package fun.fengwk.kkstudio.chatspace.dto;

import java.time.Instant;
import java.util.List;

public record ChatSpaceSchedulePreviewDTO(List<Instant> next) {}
