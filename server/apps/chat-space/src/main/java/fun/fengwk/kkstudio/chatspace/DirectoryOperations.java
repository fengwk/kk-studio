package fun.fengwk.kkstudio.chatspace;

import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Protocol adapters only. No operation accepts an actor or a space from the command line. */
@Configuration(proxyBeanMethods = false)
class DirectoryOperations {
  private final ChatSpaceDirectory directory;
  private final ChatSpaceSessions sessions;
  private final ExecutionLookup executions;
  private final PlatformTransactionManager transactions;
  private final ObjectMapper json;

  DirectoryOperations(
      ChatSpaceDirectory directory,
      ChatSpaceSessions sessions,
      ExecutionLookup executions,
      PlatformTransactionManager transactions,
      ObjectMapper json) {
    this.directory = directory;
    this.sessions = sessions;
    this.executions = executions;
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
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      }

      @Override
      public ExecutionResult execute(
          Execution execution, Long executionId, List<String> args, String invocationId) {
        if (executionId == null
            || executionId <= 0
            || execution.space() == null
            || execution.actor() == null) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
        }
        Supplier<Object> action;
        try {
          action = parse(name, execution.actor(), execution.space(), args);
        } catch (IllegalArgumentException invalid) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
        }
        var tx = new TransactionTemplate(transactions);
        boolean read = name.equals("trash.list");
        tx.setReadOnly(read);
        tx.setIsolationLevel(
            read
                ? TransactionDefinition.ISOLATION_REPEATABLE_READ
                : TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx.execute(
            status -> {
              if (executions.find(executionId).filter(execution::equals).isEmpty()) {
                return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
              }
              Object result = action.get();
              if (!read && executions.find(executionId).filter(execution::equals).isEmpty()) {
                status.setRollbackOnly();
                return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
              }
              return ExecutionOperations.success(json, result);
            });
      }
    };
  }

  private Supplier<Object> parse(String name, Long actor, Long space, List<String> args) {
    if (name.equals("group.create")) {
      var options = options(args, Set.of("--name", "--parent"));
      var command =
          new ChatSpaceDirectory.CreateGroup(
              parent(options.getOrDefault("--parent", "root")), required(options, "--name"));
      return () -> Map.of("groupId", directory.createGroup(actor, space, command).id().toString());
    }
    if (name.equals("trash.list")) {
      var options = options(args, Set.of("--from", "--limit"));
      Long from = optionalId(options.get("--from"));
      long limit = DecimalLongs.parsePositive(options.getOrDefault("--limit", "20"), "limit");
      if (limit > 100) {
        throw new IllegalArgumentException();
      }
      return () ->
          Map.of(
              "sessions",
              sessions.trash(actor, space, from, (int) limit).stream()
                  .map(
                      item ->
                          Map.of(
                              "sessionId",
                              item.sessionId().toString(),
                              "title",
                              item.title(),
                              "position",
                              item.position()))
                  .toList());
    }
    if (args.isEmpty()) {
      throw new IllegalArgumentException();
    }
    Long id = DecimalLongs.parsePositive(args.getFirst(), "id");
    var flags = args.subList(1, args.size());
    boolean group = name.startsWith("group.");
    Runnable action;
    switch (name) {
      case "group.rename", "session.rename" -> {
        String field = group ? "name" : "title";
        var values = options(flags, Set.of("--" + field, "--expect-" + field));
        var command =
            new ChatSpaceDirectory.Rename(
                id, required(values, "--" + field), required(values, "--expect-" + field));
        action =
            group
                ? () -> directory.renameGroup(actor, space, command)
                : () -> sessions.rename(actor, space, command);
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
        action =
            group
                ? () -> directory.moveGroup(actor, space, command)
                : () -> directory.moveSession(actor, space, command);
      }
      case "group.remove", "session.remove" -> {
        if (!flags.isEmpty()) {
          throw new IllegalArgumentException();
        }
        action =
            group
                ? () -> directory.deleteGroup(actor, space, id)
                : () -> sessions.removeCurrent(actor, space, id);
      }
      case "trash.restore" -> {
        var values = options(flags, Set.of("--to"));
        var command = new ChatSpaceSessions.Restore(id, parent(required(values, "--to")));
        action = () -> sessions.restore(actor, space, command);
      }
      case "trash.delete" -> {
        if (flags.isEmpty()) {
          return () -> preview(sessions.inspectDelete(actor, space, id));
        }
        UUID token =
            Uuids.parseCanonicalOrNull(
                required(options(flags, Set.of("--confirmation")), "--confirmation"));
        if (token == null) {
          throw new IllegalArgumentException();
        }
        action =
            () ->
                sessions.deletePermanently(
                    actor, space, new ChatSpaceSessions.ConfirmedDelete(id, token));
      }
      default -> throw new IllegalArgumentException();
    }
    return () -> {
      action.run();
      return Map.of(group ? "groupId" : "sessionId", id.toString());
    };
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
