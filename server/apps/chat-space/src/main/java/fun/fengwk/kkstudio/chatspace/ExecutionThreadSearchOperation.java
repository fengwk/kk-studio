package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceThreadSearch.ById;
import fun.fengwk.kkstudio.chatspace.ChatSpaceThreadSearch.Scope;
import fun.fengwk.kkstudio.chatspace.ChatSpaceThreadSearch.StandardScope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionThreadPage;

import java.nio.charset.StandardCharsets;
import java.util.Set;

@Component
record ExecutionThreadSearchOperation(ChatSpaceThreadSearch search, ObjectMapper json)
    implements ExecutionOperations.Operation {
  @Override
  public String name() {
    return "thread.search";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var args = input.args();
    if (args.isEmpty()) {
      return invalid();
    }
    String query = args.getFirst();
    if (query.length() > 1024
        || query.isBlank()
        || query.indexOf(0) >= 0
        || query.getBytes(StandardCharsets.UTF_8).length > 1024) {
      return invalid();
    }
    Scope scope;
    Long anchor;
    int limit;
    try {
      var options = ExecutionThreadPage.options(args, 1, Set.of("--in", "--from", "--limit"));
      scope =
          switch (options.get("--in")) {
            case null -> StandardScope.CURRENT;
            case "topics" -> StandardScope.TOPICS;
            default -> new ById(ExecutionThreadPage.id(options.get("--in")));
          };
      var from = options.get("--from");
      anchor = from == null ? null : ExecutionThreadPage.id(from);
      limit = ExecutionThreadPage.limit(options);
    } catch (IllegalArgumentException badArgs) {
      return invalid();
    }
    return search
        .search(input.execution(), scope, query, anchor, limit)
        .map(rows -> ExecutionThreadPage.render(json, rows, limit, false))
        .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
  }

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }
}
