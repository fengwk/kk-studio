package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Protocol adapters only. No operation accepts an actor or a space from the command line. */
@Configuration(proxyBeanMethods = false)
class DirectoryOperations {
  private final ExecutionTransactions transactions;
  private final ObjectMapper json;

  DirectoryOperations(ExecutionTransactions transactions, ObjectMapper json) {
    this.transactions = transactions;
    this.json = json;
  }

  @Bean
  Operation groupCreate() {
    return operation("group.create");
  }

  @Bean
  Operation groupRename() {
    return operation("group.rename");
  }

  @Bean
  Operation groupMove() {
    return operation("group.move");
  }

  @Bean
  Operation groupRemove() {
    return operation("group.remove");
  }

  @Bean
  Operation sessionRename() {
    return operation("session.rename");
  }

  @Bean
  Operation sessionMove() {
    return operation("session.move");
  }

  @Bean
  Operation sessionRemove() {
    return operation("session.remove");
  }

  @Bean
  Operation trashList() {
    return operation("trash.list");
  }

  @Bean
  Operation trashRestore() {
    return operation("trash.restore");
  }

  @Bean
  Operation trashDelete() {
    return operation("trash.delete");
  }

  private Operation operation(String name) {
    return new Operation() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public ExecutionResult execute(Execution execution, List<String> args) {
        return execute(execution, null, args, null);
      }

      @Override
      public ExecutionResult execute(
          Execution execution, Long executionId, List<String> args, String invocationId) {
        return transactions
            .directory(execution, executionId)
            .flatMap(scope -> dispatch(name, scope, args))
            .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
      }
    };
  }

  private Optional<ExecutionResult> dispatch(
      String name, ExecutionTransactions.Directory scope, List<String> args) {
    Supplier<Optional<ExecutionResult>> action;
    try {
      action = parse(name, scope, args);
    } catch (IllegalArgumentException invalid) {
      return Optional.of(
          ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS));
    }
    return action.get();
  }

  private Supplier<Optional<ExecutionResult>> parse(
      String name, ExecutionTransactions.Directory scope, List<String> args) {
    boolean group = name.startsWith("group.");
    Function<Long, ExecutionResult> receipt =
        id ->
            ExecutionOperations.success(
                json, Map.of(group ? "groupId" : "sessionId", id.toString()));
    if (name.equals("group.create")) {
      var options = options(args, Set.of("--name", "--parent"));
      var command =
          new ChatSpaceDirectory.CreateGroup(
              parent(options.getOrDefault("--parent", "root")), required(options, "--name"));
      return () -> scope.createGroup(command, receipt);
    }
    if (name.equals("trash.list")) {
      var options = options(args, Set.of("--from", "--limit"));
      Long from = optionalId(options.get("--from"));
      long limit = DecimalLongs.parsePositive(options.getOrDefault("--limit", "20"), "limit");
      if (limit > 100) {
        throw new IllegalArgumentException();
      }
      return () ->
          scope.trash(
              from,
              (int) limit,
              items ->
                  ExecutionOperations.success(
                      json,
                      Map.of(
                          "sessions",
                          items.stream()
                              .map(
                                  item ->
                                      Map.of(
                                          "sessionId",
                                          item.sessionId().toString(),
                                          "title",
                                          item.title(),
                                          "position",
                                          item.position()))
                              .toList())));
    }
    if (args.isEmpty()) {
      throw new IllegalArgumentException();
    }
    Long id = DecimalLongs.parsePositive(args.getFirst(), "id");
    var flags = args.subList(1, args.size());
    switch (name) {
      case "group.rename", "session.rename" -> {
        String field = group ? "name" : "title";
        var values = options(flags, Set.of("--" + field, "--expect-" + field));
        var command =
            new ChatSpaceDirectory.Rename(
                id, required(values, "--" + field), required(values, "--expect-" + field));
        return () -> scope.rename(group, command, receipt);
      }
      case "group.move", "session.move" -> {
        var values = options(flags, Set.of("--to", "--expect-parent", "--before", "--after"));
        if (values.containsKey("--before") && values.containsKey("--after")) {
          throw new IllegalArgumentException();
        }
        var command =
            new ChatSpaceDirectory.Move(
                id,
                parent(required(values, "--to")),
                parent(required(values, "--expect-parent")),
                optionalId(values.get("--before")),
                optionalId(values.get("--after")));
        return () -> scope.move(group, command, receipt);
      }
      case "group.remove", "session.remove" -> {
        if (!flags.isEmpty()) {
          throw new IllegalArgumentException();
        }
        return () -> scope.remove(group, id, receipt);
      }
      case "trash.restore" -> {
        var values = options(flags, Set.of("--to"));
        var command = new ChatSpaceSessions.Restore(id, parent(required(values, "--to")));
        return () -> scope.restore(command, receipt);
      }
      case "trash.delete" -> {
        if (flags.isEmpty()) {
          return () ->
              scope.inspectDelete(id, value -> ExecutionOperations.success(json, preview(value)));
        }
        UUID token =
            Uuids.parseCanonicalOrNull(
                required(options(flags, Set.of("--confirmation")), "--confirmation"));
        if (token == null) {
          throw new IllegalArgumentException();
        }
        return () -> scope.delete(new ChatSpaceSessions.ConfirmedDelete(id, token), receipt);
      }
      default -> throw new IllegalArgumentException();
    }
  }

  private static Object preview(ChatSpaceSessions.DeleteScope preview) {
    return Map.of(
        "confirmationRequired",
        true,
        "sessions",
        preview.sessions().stream()
            .map(s -> Map.of("id", s.id().toString(), "title", s.title()))
            .toList(),
        "threads",
        preview.threads().stream()
            .map(
                t ->
                    Map.of(
                        "id",
                        t.id().toString(),
                        "sessionId",
                        t.sessionId().toString(),
                        "rootId",
                        t.rootId().toString(),
                        "headId",
                        t.headId().toString()))
            .toList());
  }

  private static Map<String, String> options(List<String> flags, Set<String> allowed) {
    if (flags.size() % 2 != 0) {
      throw new IllegalArgumentException();
    }
    var values = new HashMap<String, String>();
    for (int i = 0; i < flags.size(); i += 2) {
      String flag = flags.get(i);
      if (!allowed.contains(flag) || values.putIfAbsent(flag, flags.get(i + 1)) != null) {
        throw new IllegalArgumentException();
      }
    }
    return values;
  }

  private static String required(Map<String, String> values, String key) {
    String value = values.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException();
    }
    return value;
  }

  private static @Nullable Long parent(String value) {
    return "root".equals(value) ? null : DecimalLongs.parsePositive(value, "parent");
  }

  private static @Nullable Long optionalId(@Nullable String value) {
    return value == null ? null : DecimalLongs.parsePositive(value, "id");
  }
}
