package fun.fengwk.kkstudio.platform.harness.dto;

import java.util.List;

/**
 * Items written after the requested revision, in display order. An item already seen can appear
 * again when its tool call changes state. {@code revision} is the next request's starting point.
 */
public record LocalSubagentContentDTO(
    LocalSubagentDTO subagent, long revision, List<LocalSubagentItemDTO> items) {}
