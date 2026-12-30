package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunPageDTO;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Empty means execution denied. Project results before rechecking and committing; failures
 * propagate.
 */
@Service
final class ExecutionTransactions {
  private final TransactionTemplate reads;
  private final TransactionTemplate writes;
  private final ChatSpaceDirectory directory;
  private final ChatSpaceSessions sessions;
  private final ChatSpaceSchedules schedules;

  ExecutionTransactions(
      PlatformTransactionManager manager,
      ChatSpaceDirectory directory,
      ChatSpaceSessions sessions,
      ChatSpaceSchedules schedules) {
    reads = snapshot(manager);
    writes = new TransactionTemplate(manager);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.directory = directory;
    this.sessions = sessions;
    this.schedules = schedules;
  }

  static TransactionTemplate snapshot(PlatformTransactionManager manager) {
    var snapshot = new TransactionTemplate(manager);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return snapshot;
  }

  Optional<Directory> directory(Execution execution, Long targetSpace, BooleanSupplier authorized) {
    if (execution.space() == null || execution.actor() == null) {
      return Optional.empty();
    }
    return Optional.of(new Directory(execution.actor(), targetSpace, authorized));
  }

  final class Directory {
    private final Long actor;
    private final Long space;
    private final BooleanSupplier authorized;

    private Directory(Long actor, Long space, BooleanSupplier authorized) {
      this.actor = actor;
      this.space = space;
      this.authorized = authorized;
    }

    <T> Optional<T> createGroup(ChatSpaceDirectory.CreateGroup command, Function<Long, T> result) {
      return write(
          authorized, () -> result.apply(directory.createGroup(actor, space, command).id()));
    }

    <T> Optional<T> renameBranch(ChatSpaceDirectory.Rename command, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            sessions.renameBranch(actor, space, command);
            return result.apply(command.id());
          });
    }

    <T> Optional<T> rename(
        boolean group, ChatSpaceDirectory.Rename command, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            if (group) {
              directory.renameGroup(actor, space, command);
            } else {
              sessions.rename(actor, space, command);
            }
            return result.apply(command.id());
          });
    }

    <T> Optional<T> move(boolean group, ChatSpaceDirectory.Move command, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            if (group) {
              directory.moveGroup(actor, space, command);
            } else {
              directory.moveSession(actor, space, command);
            }
            return result.apply(command.id());
          });
    }

    <T> Optional<T> removeGroup(
        Long id, Function<String, Optional<T>> confirm, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            String name = directory.lockGroupDeletion(actor, space, id);
            var pending = confirm.apply(name);
            if (pending.isPresent()) {
              return pending.get();
            }
            directory.deleteGroup(actor, space, id);
            return result.apply(id);
          });
    }
  }

  record SchedulePageRequest(@Nullable Long from, int limit) {}

  record SchedulePage(List<ChatSpaceScheduleDTO> items, @Nullable Long nextFrom) {}

  record ScheduleCreation(UUID key, ChatSpaceScheduleDraftDTO draft) {}

  Schedules schedules(ExecutionRequest input) {
    return new Schedules(input);
  }

  final class Schedules {
    private final Long actor;
    private final Long space;
    private final Long executionId;
    private final BooleanSupplier authorized;

    private Schedules(ExecutionRequest input) {
      actor = input.execution().actor();
      space = input.execution().space();
      executionId = input.executionId();
      authorized = input.authorized();
    }

    Long space() {
      return space;
    }

    <T> Optional<T> history(
        Long id,
        Supplier<SchedulePageRequest> request,
        Function<ChatSpaceScheduleRunPageDTO, T> result) {
      return query(
          () -> {
            var page = request.get();
            return result.apply(schedules.history(actor, id, page.from(), page.limit()));
          });
    }

    <T> Optional<T> run(
        Long id,
        Supplier<UUID> key,
        ChatSpaceScheduleDispatcher dispatcher,
        Function<ChatSpaceScheduleRunDTO, T> result) {
      BooleanSupplier admitted = () -> authorizedNow(authorized);
      if (!admitted.getAsBoolean()) {
        return Optional.empty();
      }
      try {
        T receipt = result.apply(dispatcher.run(actor, id, key.get(), admitted));
        return admitted.getAsBoolean() ? Optional.of(receipt) : Optional.empty();
      } catch (ChatSpaceScheduleDispatcher.ExecutionDenied denied) {
        return Optional.empty();
      }
    }

    // Schedule payloads are evaluated only after admission, inside the product transaction.
    <T> Optional<T> list(Supplier<SchedulePageRequest> request, Function<SchedulePage, T> result) {
      return query(
          () -> {
            var page = request.get();
            int limit = page.limit();
            var rows = schedules.list(actor, page.from(), limit + 1);
            return result.apply(
                rows.size() <= limit
                    ? new SchedulePage(rows, null)
                    : new SchedulePage(rows.subList(0, limit), rows.get(limit - 1).id()));
          });
    }

    <T> Optional<T> info(Long id, Function<ChatSpaceScheduleDTO, T> result) {
      return query(() -> result.apply(schedules.info(actor, id)));
    }

    private <T> Optional<T> query(Supplier<T> command) {
      var result = read(authorized, command);
      return authorized.getAsBoolean() ? result : Optional.empty();
    }

    <T> Optional<T> create(
        Supplier<ScheduleCreation> request, Function<ChatSpaceScheduleDTO, T> result) {
      return write(
          authorized,
          () -> {
            var creation = request.get();
            return result.apply(schedules.create(actor, creation.key(), creation.draft()));
          });
    }

    <T> Optional<T> patch(
        Long id,
        Supplier<ChatSpaceSchedulePatchDTO> patch,
        Function<ChatSpaceScheduleDTO, T> result) {
      return write(authorized, () -> result.apply(schedules.patch(actor, id, patch.get())));
    }

    <T> Optional<T> remove(
        Long id,
        LongSupplier version,
        CliConfirmations confirmations,
        @Nullable String confirmation,
        Function<CliConfirmations.Pending, T> pending,
        Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            var locked = schedules.lockForDeletion(actor, id, version.getAsLong());
            if (!authorizedNow(authorized)) {
              throw DomainException.forbidden(
                  "EXECUTION_FORBIDDEN", "Execution is no longer authorized");
            }
            var action =
                new CliConfirmations.Action(
                    actor,
                    executionId,
                    "schedule.remove",
                    id,
                    locked.title(),
                    locked.version(),
                    null,
                    null);
            if (confirmation == null) {
              return pending.apply(confirmations.request(action));
            }
            confirmations.consume(action, confirmation);
            schedules.deleteLocked(locked);
            return result.apply(id);
          });
    }
  }

  private <T> Optional<T> read(BooleanSupplier authorized, Supplier<T> command) {
    return reads.execute(
        status -> authorized.getAsBoolean() ? Optional.of(command.get()) : Optional.empty());
  }

  boolean authorizedNow(BooleanSupplier authorized) {
    return Boolean.TRUE.equals(reads.execute(ignored -> authorized.getAsBoolean()));
  }

  <T> Optional<T> write(BooleanSupplier authorized, Supplier<T> command) {
    if (!authorized.getAsBoolean()) {
      return Optional.empty();
    }
    return writes.execute(
        status -> {
          T result = command.get();
          // Product locks can outlive the source execution. Check the latest committed state in
          // a fresh, consistent snapshot, not the READ COMMITTED product transaction.
          if (!authorizedNow(authorized)) {
            status.setRollbackOnly();
            return Optional.empty();
          }
          return Optional.of(result);
        });
  }
}
