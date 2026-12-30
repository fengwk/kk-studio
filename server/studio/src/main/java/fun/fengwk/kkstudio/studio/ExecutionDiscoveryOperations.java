package fun.fengwk.kkstudio.studio;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

@Configuration(proxyBeanMethods = false)
class ExecutionDiscoveryOperations {
  private final ObjectMapper json;
  private final ExecutionDiscovery discovery;
  private final ChatSpaceService spaces;
  private final ExecutionTransactions transactions;
  private final CliConfirmations confirmations;

  ExecutionDiscoveryOperations(
      ObjectMapper json,
      ExecutionDiscovery discovery,
      ChatSpaceService spaces,
      ExecutionTransactions transactions,
      CliConfirmations confirmations) {
    this.confirmations = confirmations;
    this.json = json;
    this.discovery = discovery;
    this.spaces = spaces;
    this.transactions = transactions;
  }

  @Bean
  Operation executionUserShow() {
    return operation("user.show");
  }

  @Bean
  Operation executionUserSpaceList() {
    return operation("user.space.list");
  }

  @Bean
  Operation executionUserSpaceCreate() {
    return operation("user.space.create");
  }

  @Bean
  Operation executionSpaceShow() {
    return operation("space.show");
  }

  @Bean
  Operation executionSpaceList() {
    return operation("space.list");
  }

  @Bean
  Operation executionSpaceMemberList() {
    return operation("space.member.list");
  }

  @Bean
  Operation executionSpaceMemberAdd() {
    return operation("space.member.add");
  }

  @Bean
  Operation executionSpaceMemberRemove() {
    return operation("space.member.remove");
  }

  @Bean
  Operation executionSpaceRename() {
    return operation("space.rename");
  }

  @Bean
  Operation executionSpaceTransfer() {
    return operation("space.transfer");
  }

  @Bean
  Operation executionSpaceDelete() {
    return operation("space.delete");
  }

  @Bean
  Operation executionSessionShow() {
    return operation("session.show");
  }

  @Bean
  Operation executionFolderShow() {
    return operation("folder.show");
  }

  @Bean
  Operation executionEnvironmentList() {
    return operation("environment.list");
  }

  @Bean
  Operation executionEnvironmentShow() {
    return operation("environment.show");
  }

  @Bean
  Operation executionThreadList() {
    return operation("thread.list");
  }

  private Operation operation(String name) {
    return new Operation() {
      public String name() {
        return name;
      }

      public ExecutionResult execute(ExecutionRequest request) {
        if (!request.authorized().getAsBoolean()) {
          return denied();
        }
        Supplier<ExecutionResult> command;
        try {
          command = parse(name, request);
        } catch (IllegalArgumentException invalid) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
        }
        return command.get();
      }
    };
  }

  private Supplier<ExecutionResult> parse(String name, ExecutionRequest request) {
    var args = request.args();
    Long actor = request.execution().actor();
    switch (name) {
      case "user.space.list" -> {
        if (!args.isEmpty()) {
          throw new IllegalArgumentException();
        }
        return () ->
            success(
                Map.of(
                    "items",
                    spaces.openWorkbench(actor).stream()
                        .map(ExecutionDiscovery::profile)
                        .toList()));
      }
      case "user.space.create" -> {
        var flags = DelegationFlags.parse(args, Set.of("--name"), Set.of());
        String title = DelegationFlags.text(flags, "--name");
        return write(request, () -> ExecutionDiscovery.profile(spaces.create(actor, title)));
      }
      case "space.member.add", "space.member.remove" -> {
        Long user = DecimalLongs.parsePositive(args.isEmpty() ? null : args.getFirst(), "id");
        var flags =
            DelegationFlags.parse(args.subList(1, args.size()), Set.of(), Set.of("--space"));
        Long space =
            Objects.requireNonNullElse(
                DelegationFlags.optionalId(flags, "--space"), request.execution().space());
        return write(
            request,
            () -> {
              if (name.equals("space.member.add")) {
                spaces.putMember(actor, space, user);
              } else {
                spaces.removeMember(actor, space, user);
              }
              return Map.of("spaceId", space.toString(), "userId", user.toString());
            });
      }
      case "space.rename", "space.transfer", "space.delete" -> {
        Long space = DecimalLongs.parsePositive(args.isEmpty() ? null : args.getFirst(), "id");
        var required =
            switch (name) {
              case "space.rename" -> Set.of("--expect-version", "--name");
              case "space.transfer" -> Set.of("--expect-version", "--user");
              default -> Set.of("--expect-version");
            };
        var flags =
            DelegationFlags.parse(
                args.subList(1, args.size()),
                required,
                name.equals("space.rename") ? Set.of() : Set.of("--confirmation"));
        String raw = flags.get("--expect-version");
        long version = "0".equals(raw) ? 0 : DecimalLongs.parsePositive(raw, "version");
        if (name.equals("space.rename")) {
          String title = DelegationFlags.text(flags, "--name");
          return write(
              request,
              () -> ExecutionDiscovery.profile(spaces.rename(actor, space, version, title)));
        }
        if (flags.containsKey("--confirmation")) {
          DelegationFlags.uuid(flags, "--confirmation");
        }
        Long recipient = DelegationFlags.optionalId(flags, "--user");
        String token = flags.get("--confirmation");
        Supplier<ExecutionResult> command =
            () -> {
              var current =
                  recipient == null
                      ? spaces.lockDeletion(actor, space, version)
                      : spaces.lockTransfer(actor, space, recipient, version);
              var action =
                  new CliConfirmations.Action(
                      actor,
                      request.executionId(),
                      name,
                      space,
                      current.title(),
                      current.version(),
                      recipient,
                      null);
              if (!transactions.authorizedNow(request.authorized())) {
                return denied();
              }
              if (token == null) {
                return success(confirmations.request(action));
              }
              confirmations.consume(action, token);
              if (recipient != null) {
                return success(
                    ExecutionDiscovery.profile(spaces.transfer(actor, space, recipient, version)));
              }
              spaces.delete(actor, space, version, current.title());
              return success(Map.of("spaceId", space.toString()));
            };
        return () -> {
          try {
            return transactions
                .write(request.authorized(), command)
                .orElseGet(ExecutionDiscoveryOperations::denied);
          } catch (DomainException rejected) {
            if (rejected.code() == DomainErrorCode.VERSION_CONFLICT) {
              return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
            }
            throw rejected;
          }
        };
      }
      default -> {
        var parsed = ExecutionDiscoveryArgs.parse(name, args);
        return () -> discovery.read(request.execution(), name, parsed);
      }
    }
  }

  private Supplier<ExecutionResult> write(ExecutionRequest request, Supplier<Object> mutation) {
    return () ->
        transactions
            .write(request.authorized(), () -> success(mutation.get()))
            .orElseGet(ExecutionDiscoveryOperations::denied);
  }

  private ExecutionResult success(Object result) {
    return ExecutionOperations.success(json, result);
  }

  private static ExecutionResult denied() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }
}
