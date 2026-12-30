package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** Protocol adapters only. No operation accepts an actor from the command line. */
@Configuration(proxyBeanMethods = false)
class DirectoryOperations {
  private final ExecutionTransactions transactions;
  private final ObjectMapper json;

  private final CliConfirmations confirmations;

  DirectoryOperations(
      ExecutionTransactions transactions, ObjectMapper json, CliConfirmations confirmations) {
    this.confirmations = confirmations;
    this.transactions = transactions;
    this.json = json;
  }

  @Bean
  Operation folderCreate() {
    return operation("folder.create");
  }

  @Bean
  Operation folderRename() {
    return operation("folder.rename");
  }

  @Bean
  Operation folderMove() {
    return operation("folder.move");
  }

  @Bean
  Operation folderRemove() {
    return operation("folder.remove");
  }

  @Bean
  Operation sessionRename() {
    return operation("session.rename");
  }

  @Bean
  Operation sessionMove() {
    return operation("session.move");
  }

  private Operation operation(String name) {
    return new Operation() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public ExecutionResult execute(ExecutionRequest request) {
        var args = new ArrayList<>(request.args());
        Long space = request.execution().space();
        for (int i = name.equals("folder.create") ? 0 : 1; i + 1 < args.size(); i += 2) {
          if (args.get(i).equals("--space")) {
            args.remove(i);
            try {
              space = DecimalLongs.parsePositive(args.remove(i), "space");
            } catch (IllegalArgumentException invalid) {
              return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
            }
            break;
          }
        }
        return transactions
            .directory(request.execution(), space, request.authorized())
            .flatMap(scope -> dispatch(name, scope, args, request))
            .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
      }
    };
  }

  private Optional<ExecutionResult> dispatch(
      String name,
      ExecutionTransactions.Directory scope,
      List<String> args,
      ExecutionRequest request) {
    Supplier<Optional<ExecutionResult>> action;
    try {
      action = parse(name, scope, args, request);
    } catch (IllegalArgumentException invalid) {
      return Optional.of(
          ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS));
    }
    return action.get();
  }

  private Supplier<Optional<ExecutionResult>> parse(
      String name,
      ExecutionTransactions.Directory scope,
      List<String> args,
      ExecutionRequest request) {
    boolean folder = name.startsWith("folder.");
    Function<Long, ExecutionResult> receipt =
        id ->
            ExecutionOperations.success(
                json, Map.of(folder ? "folderId" : "sessionId", id.toString()));
    if (name.equals("folder.create")) {
      var options = options(args, Set.of("--name", "--parent"));
      var command =
          new SpaceDirectory.CreateFolder(
              parent(options.getOrDefault("--parent", "root")), required(options, "--name"));
      return () -> scope.createFolder(command, receipt);
    }
    if (args.isEmpty()) {
      throw new IllegalArgumentException();
    }
    Long id = DecimalLongs.parsePositive(args.getFirst(), "id");
    var flags = args.subList(1, args.size());
    switch (name) {
      case "folder.rename", "session.rename" -> {
        String field = folder ? "name" : "title";
        var values = options(flags, Set.of("--" + field, "--expect-" + field));
        var command =
            new SpaceDirectory.Rename(
                id, required(values, "--" + field), required(values, "--expect-" + field));
        return () -> scope.rename(folder, command, receipt);
      }
      case "folder.move", "session.move" -> {
        var values = options(flags, Set.of("--to", "--expect-parent", "--before", "--after"));
        if (values.containsKey("--before") && values.containsKey("--after")) {
          throw new IllegalArgumentException();
        }
        var command =
            new SpaceDirectory.Move(
                id,
                parent(required(values, "--to")),
                parent(required(values, "--expect-parent")),
                optionalId(values.get("--before")),
                optionalId(values.get("--after")));
        return () -> scope.move(folder, command, receipt);
      }
      case "folder.remove" -> {
        var values = options(flags, Set.of("--confirmation"));
        String token = values.get("--confirmation");
        if (token != null) {
          DelegationFlags.uuid(values, "--confirmation");
        }
        return () ->
            scope.removeFolder(
                id,
                title -> {
                  if (!transactions.authorizedNow(request.authorized())) {
                    return Optional.of(
                        ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
                  }
                  var action =
                      new CliConfirmations.Action(
                          request.execution().actor(),
                          request.executionId(),
                          name,
                          id,
                          title,
                          null,
                          null,
                          null);
                  if (token == null) {
                    return Optional.of(
                        ExecutionOperations.success(json, confirmations.request(action)));
                  }
                  confirmations.consume(action, token);
                  return Optional.empty();
                },
                receipt);
      }
      default -> throw new IllegalArgumentException();
    }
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
