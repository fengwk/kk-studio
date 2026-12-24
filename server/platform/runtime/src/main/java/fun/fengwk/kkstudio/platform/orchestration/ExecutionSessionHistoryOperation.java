package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSessionEntryDTO;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Paged visible history for the current or another visible user Thread. */
@Component
class ExecutionSessionHistoryOperation implements ExecutionOperations.Operation {
  private static final int PAGE_SIZE = 100;
  private final ExecutionSessionHistory histories;
  private final HarnessResponseCatalog catalog;
  private final ObjectMapper json;

  ExecutionSessionHistoryOperation(
      ExecutionSessionHistory histories, HarnessResponseCatalog catalog, ObjectMapper json) {
    this.histories = histories;
    this.catalog = catalog;
    this.json = json;
  }

  @Override
  public String name() {
    return "session.history";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    Arguments parsed = parse(args);
    if (parsed == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    UUID threadId = parsed.threadId() == null ? execution.rootThread() : parsed.threadId();
    var path = histories.currentPath(execution, threadId);
    if (path == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    List<Entry> entries = path.entries();
    int start = 0;
    if (parsed.cursor() != null) {
      start = -1;
      for (int i = 0; i < entries.size(); i++) {
        if (entries.get(i).id().equals(parsed.cursor())) {
          start = i + 1;
          break;
        }
      }
      if (start < 0) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
    }
    int end = Math.min(entries.size(), start + PAGE_SIZE);
    List<Entry> page = entries.subList(start, end);
    var lookup = catalog.lookup(List.of(), page, List.of(), List.of());
    List<HarnessSessionEntryDTO> items =
        page.stream()
            .map(entry -> HarnessRuntimeResponseMapper.toEntryDto(entry, null, lookup))
            .toList();
    String nextCursor = end < entries.size() ? entries.get(end - 1).id().toString() : null;
    Map<String, Object> response = new LinkedHashMap<>();
    response.put("threadId", threadId);
    response.put("items", items);
    response.put("nextCursor", nextCursor);
    return ExecutionOperations.success(json, response);
  }

  private static Arguments parse(List<String> args) {
    UUID thread = null;
    UUID cursor = null;
    for (int i = 0; i < args.size(); i++) {
      String arg = args.get(i);
      if (arg.startsWith("--thread=")) {
        if (thread != null
            || (thread = ExecutionSessionHistory.parseCanonicalUuid(arg.substring(9))) == null) {
          return null;
        }
      } else if ("--thread".equals(arg)) {
        if (thread != null || ++i >= args.size()) {
          return null;
        }
        thread = ExecutionSessionHistory.parseCanonicalUuid(args.get(i));
        if (thread == null) {
          return null;
        }
      } else if (arg.startsWith("--cursor=")) {
        if (cursor != null
            || (cursor = ExecutionSessionHistory.parseCanonicalUuid(arg.substring(9))) == null) {
          return null;
        }
      } else if ("--cursor".equals(arg)) {
        if (cursor != null || ++i >= args.size()) {
          return null;
        }
        cursor = ExecutionSessionHistory.parseCanonicalUuid(args.get(i));
        if (cursor == null) {
          return null;
        }
      } else {
        return null;
      }
    }
    return new Arguments(thread, cursor);
  }

  private record Arguments(UUID threadId, UUID cursor) {}
}
