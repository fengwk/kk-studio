package fun.fengwk.kkstudio.platform.interaction;

import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Wire adapters for the same interaction actions used by Web. */
@Configuration(proxyBeanMethods = false)
class ExecutionThreadInteractionOperations {
  @Bean
  Operation threadInteractions(ExecutionInteractionService service, ObjectMapper json) {
    return new InteractionOperation("thread.interactions", Action.LIST, service, json);
  }

  @Bean
  Operation threadApprove(ExecutionInteractionService service, ObjectMapper json) {
    return new InteractionOperation("thread.approve", Action.APPROVE, service, json);
  }

  @Bean
  Operation threadDeny(ExecutionInteractionService service, ObjectMapper json) {
    return new InteractionOperation("thread.deny", Action.DENY, service, json);
  }

  @Bean
  Operation threadAnswer(ExecutionInteractionService service, ObjectMapper json) {
    return new InteractionOperation("thread.answer", Action.ANSWER, service, json);
  }

  @Bean
  Operation threadDecline(ExecutionInteractionService service, ObjectMapper json) {
    return new InteractionOperation("thread.decline", Action.DECLINE, service, json);
  }

  private enum Action {
    LIST,
    APPROVE,
    DENY,
    ANSWER,
    DECLINE
  }

  private record InteractionOperation(
      String name, Action action, ExecutionInteractionService service, ObjectMapper json)
      implements Operation {
    @Override
    public ExecutionResult execute(ExecutionRequest input) {
      var execution = input.execution();
      var executionId = input.executionId();
      var args = input.args();
      try {
        boolean implicitRoot =
            args.isEmpty() || (action == Action.LIST && "--cursor".equals(args.getFirst()));
        Long root = implicitRoot ? execution.rootThread() : parseId(args.getFirst());
        if (root == null) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
        }
        if (action == Action.LIST) {
          int offset = implicitRoot ? 0 : 1;
          String cursor = null;
          if (args.size() != offset) {
            if (args.size() != offset + 2
                || !"--cursor".equals(args.get(offset))
                || args.getLast().isBlank()) {
              return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
            }
            cursor = args.getLast();
          }
          return ExecutionOperations.success(
              json, listing(root, service.list(execution, executionId, root, cursor)));
        }
        var parsed = parse(args, action == Action.ANSWER);
        if (parsed == null) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
        }
        var result =
            switch (action) {
              case APPROVE, DENY -> service.decide(
                  execution,
                  executionId,
                  root,
                  parsed.interaction(),
                  parsed.key(),
                  action == Action.APPROVE
                      ? ToolApprovalDecision.ALLOWED
                      : ToolApprovalDecision.DENIED);
              case ANSWER, DECLINE -> service.answer(
                  execution,
                  executionId,
                  root,
                  parsed.interaction(),
                  parsed.key(),
                  parsed.answers());
              case LIST -> throw new IllegalStateException(
                  "The list does not take write arguments");
            };
        return switch (result.status()) {
          case "UNKNOWN" -> ExecutionOperations.diagnostic(
              "OUTCOME_UNKNOWN",
              "UNKNOWN",
              "The answer outcome is unknown. Check the original request before resending.",
              args);
          case "REJECTED" -> ExecutionOperations.diagnostic(
              "LOCAL_ANSWER_REJECTED",
              "FAILED",
              "The Local Agent rejected the answer request.",
              args);
          default -> ExecutionOperations.success(json, result);
        };
      } catch (DomainException failure) {
        return ExecutionOperations.businessFailure(failure, args);
      }
    }
  }

  private record Arguments(Long interaction, UUID key, @Nullable JsonNode answers) {}

  private static @Nullable Long parseId(String id) {
    try {
      return DecimalLongs.parsePositive(id, "id");
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static @Nullable Arguments parse(List<String> args, boolean answering) {
    if (args.size() != (answering ? 7 : 5)) {
      return null;
    }
    var flags = new HashMap<String, String>();
    for (int index = 1; index < args.size(); index += 2) {
      if (flags.putIfAbsent(args.get(index), args.get(index + 1)) != null) {
        return null;
      }
    }
    String id = flags.get("--interaction");
    String keyText = flags.get("--key");
    Long interaction = id == null ? null : parseId(id);
    UUID key = keyText == null ? null : Uuids.parseCanonicalOrNull(keyText);
    if (interaction == null || key == null) {
      return null;
    }
    if (!answering) {
      return new Arguments(interaction, key, null);
    }
    String raw = flags.get("--answers");
    if (raw == null || raw.length() > 4096 || raw.codePoints().anyMatch(Character::isISOControl)) {
      return null;
    }
    JsonNode object;
    try {
      object = JsonValues.readTree(raw);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
    if (!object.isObject() || object.size() != 1) {
      return null;
    }
    var answers = object.path("answers");
    return answers.isArray() || answers.isObject()
        ? new Arguments(interaction, key, answers)
        : null;
  }

  private static Map<String, Object> listing(Long root, InteractionPageDTO page) {
    var result = new HashMap<String, Object>();
    result.put("rootThreadId", root.toString());
    result.put(
        "items", page.getItems().stream().map(ExecutionThreadInteractionOperations::item).toList());
    result.put("hasMore", page.getNextCursor() != null);
    if (page.getNextCursor() != null) {
      result.put("nextCursor", page.getNextCursor());
    }
    return result;
  }

  private static Map<String, Object> item(InteractionDTO row) {
    return switch (row) {
      case InteractionDTO.Approval approval -> Map.of(
          "type",
          "APPROVAL",
          "interactionId",
          approval.toolInvocationId(),
          "toolName",
          approval.toolName(),
          "argumentsJson",
          approval.argumentsJson(),
          "approval",
          approval.approval(),
          "queuedSameFileCount",
          approval.queuedSameFileCount());
      case InteractionDTO.Input input -> Map.of(
          "type",
          "INPUT",
          "interactionId",
          input.toolInvocationId(),
          "argumentsJson",
          input.argumentsJson());
      case InteractionDTO.LocalApproval approval -> {
        var item = new HashMap<String, Object>();
        item.put("type", "LOCAL_APPROVAL");
        item.put("interactionId", approval.interactionId());
        item.put("toolName", approval.toolName());
        item.put("argumentsJson", approval.argumentsJson());
        item.put("action", approval.action());
        item.put("reason", approval.reason());
        item.put("truncated", approval.truncated());
        item.put("errorCode", approval.errorCode());
        yield item;
      }
      case InteractionDTO.LocalQuestion question -> Map.of(
          "type",
          "LOCAL_QUESTION",
          "interactionId",
          question.interactionId(),
          "argumentsJson",
          question.argumentsJson(),
          "answerStatus",
          question.answerStatus());
      case InteractionDTO.EnvironmentWait ignored -> throw new IllegalStateException(
          "An environment wait is not a manual interaction");
    };
  }
}
