package fun.fengwk.kkstudio.platform.orchestration.personal;

import org.springframework.dao.ConcurrencyFailureException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

record PersonalCommand(String name, ObjectMapper json, Function<Input, Object> action)
    implements Operation {
  private static final Pattern SENSITIVE =
      Pattern.compile(
          "credential|secret|password|apikey|token$|authorization|privatekey|^auth$|cookie|^confirm|^approval");
  private static final Set<String> RESTRICTED =
      Set.of(
          "yolo",
          "variables",
          "env",
          "packageid",
          "allowdelegation",
          "launchargs",
          "skillids",
          "useprojectskills",
          "mcpservers");

  @Override
  public ExecutionResult execute(ExecutionRequest request) {
    try {
      Input input = parse(request);
      if (!request.authorized().getAsBoolean()) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      }
      return ExecutionOperations.success(json, action.apply(input));
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    } catch (DomainException failure) {
      return ExecutionOperations.businessFailure(failure, request.args());
    } catch (ConcurrencyFailureException conflict) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
  }

  record Input(
      Long owner,
      Long agent,
      String subject,
      long version,
      Long user,
      ObjectNode data,
      String operation,
      Long executionId,
      BooleanSupplier authorized,
      String confirmation) {
    Long id() {
      return DecimalLongs.parsePositive(subject, "id");
    }

    <T> T body(Class<T> type) {
      return StrictJson.standard().read(data, type, "data");
    }

    <T> T update(Class<T> type) {
      data.put("expectedVersion", version);
      return body(type);
    }

    void modelType(String type) {
      require(!data.has("type") || type.equals(data.get("type").stringValue()));
      data.put("type", type);
    }
  }

  private Input parse(ExecutionRequest request) {
    List<String> args = request.args();
    String verb = name.substring(name.lastIndexOf('.') + 1);
    boolean create = verb.equals("create");
    boolean edit = verb.equals("edit");
    boolean sharing = verb.equals("share") || verb.equals("unshare");
    boolean versioned =
        edit
            || verb.equals("delete")
            || verb.equals("update")
            || verb.equals("enable")
            || verb.equals("disable");
    int count =
        switch (verb) {
          case "list" -> 0;
          case "create" -> 2;
          case "edit" -> 5;
          case "delete", "update", "share", "unshare", "enable", "disable" -> 3;
          case "show", "models", "sync", "logs" -> 1;
          default -> throw new IllegalStateException(name);
        };
    String confirmation = null;
    if (args.size() == count + 2
        && (verb.equals("delete") || name.equals("user.environment.share"))) {
      require(args.get(count).equals("--confirmation"));
      confirmation = args.getLast();
      require(Uuids.parseCanonicalOrNull(confirmation) != null);
      args = args.subList(0, count);
    }
    require(args.size() == count);
    String subject = null;
    if (!create && count > 0) {
      subject = args.getFirst();
      if (name.startsWith("user.plugin.")) {
        require(subject.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*"));
      } else {
        DecimalLongs.parsePositive(subject, "id");
      }
    }
    Long user = null;
    if (sharing) {
      require(args.get(1).equals("--user"));
      user = DecimalLongs.parsePositive(args.getLast(), "user");
    }
    long version = 0;
    if (versioned) {
      require(args.get(count - 2).equals("--expect-version"));
      version = DecimalLongs.parseNonNegative(args.getLast(), "version");
    }
    ObjectNode data = null;
    if (create || edit) {
      int index = create ? 0 : 1;
      require(args.get(index).equals("--data"));
      data = StrictJson.standard().read(args.get(index + 1), ObjectNode.class, "data");
      require(data != null && !data.isEmpty() && !data.has("expectedVersion"));
      require(!data.has("cliPermissions") || name.equals("user.agent.edit"));
      validateFields(data);
    }
    return new Input(
        request.execution().actor(),
        request.execution().agent(),
        subject,
        version,
        user,
        data,
        name,
        request.executionId(),
        request.authorized(),
        confirmation);
  }

  private static void validateFields(JsonNode node) {
    if (node.isArray()) {
      for (var item : node) {
        validateFields(item);
      }
    } else if (node.isObject()) {
      for (var entry : node.properties()) {
        String key = entry.getKey().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        require(!RESTRICTED.contains(key) && !SENSITIVE.matcher(key).find());
        JsonNode value = entry.getValue();
        if ((key.endsWith("url") || key.equals("repository")) && value.isString()) {
          URI uri = URI.create(value.stringValue());
          require(
              uri.getRawUserInfo() == null
                  && uri.getRawQuery() == null
                  && uri.getRawFragment() == null);
        }
        validateFields(value);
      }
    }
  }

  static void require(boolean valid) {
    if (!valid) {
      throw new IllegalArgumentException("invalid personal command");
    }
  }
}
