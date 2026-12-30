package fun.fengwk.kkstudio.chatspace;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscovery.Request;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryArgs.Action;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Item;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Matches;
import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryResult.Rejected;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.List;

@Configuration(proxyBeanMethods = false)
class ExecutionDiscoveryOperations {
  private static final int PAGE_BYTES = 64 * 1024;
  private final ObjectMapper json;

  ExecutionDiscoveryOperations(ObjectMapper json) {
    this.json = json;
  }

  @Bean
  Operation executionSpaceShow(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.show", Action.SHOW, discovery, json);
  }

  @Bean
  Operation executionSpaceList(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.list", Action.LIST, discovery, json);
  }

  @Bean
  Operation executionSpaceInfo(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.info", Action.INFO, discovery, json);
  }

  @Bean
  Operation executionSpaceFind(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.find", Action.FIND, discovery, json);
  }

  @Bean
  Operation executionUserShow(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("user.show", Action.ACCOUNT, discovery, json);
  }

  private record DiscoveryOperation(
      String name, Action action, ExecutionDiscovery discovery, ObjectMapper json)
      implements Operation {
    @Override
    public ExecutionResult execute(ExecutionRequest input) {
      Request request;
      try {
        request = ExecutionDiscoveryArgs.request(action, input.args());
      } catch (IllegalArgumentException invalid) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
      var result = discovery.read(input.execution(), request);
      return switch (result) {
        case Rejected.FORBIDDEN -> ExecutionOperations.failure(
            ExecutionErrorCode.EXECUTION_FORBIDDEN);
        case Rejected.UNAVAILABLE -> ExecutionOperations.failure(
            ExecutionErrorCode.EXECUTION_UNAVAILABLE);
        case Matches matches -> ExecutionOperations.success(json, page(matches));
        default -> ExecutionOperations.success(json, result);
      };
    }

    private Page page(Matches matches) {
      int bytes = 128; // Page envelope, including a full continuation ID.
      int count = 0;
      for (Item item : matches.items()) {
        bytes += json.writeValueAsBytes(item).length + 1;
        if (bytes > PAGE_BYTES) {
          break;
        }
        count++;
      }
      var items = matches.items().subList(0, count);
      boolean limited = count < matches.items().size();
      return new Page(items, limited || matches.more() ? items.getLast().id() : null, limited);
    }
  }

  private record Page(
      List<Item> items,
      @JsonInclude(Include.ALWAYS) @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Nullable Long nextFrom,
      boolean budgetLimited) {}
}
