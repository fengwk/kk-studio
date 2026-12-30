package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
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

  Optional<Directory> directory(Execution execution, BooleanSupplier authorized) {
    if (execution.space() == null || execution.actor() == null) {
      return Optional.empty();
    }
    return Optional.of(new Directory(execution, authorized));
  }

  final class Directory {
    private final Long actor;
    private final Long space;
    private final BooleanSupplier authorized;

    private Directory(Execution execution, BooleanSupplier authorized) {
      actor = execution.actor();
      space = execution.space();
      this.authorized = authorized;
    }

    <T> Optional<T> trash(
        @Nullable Long from, int limit, Function<List<ChatSpaceSessions.TrashItem>, T> result) {
      return read(authorized, () -> result.apply(sessions.trash(actor, space, from, limit)));
    }

    <T> Optional<T> createGroup(ChatSpaceDirectory.CreateGroup command, Function<Long, T> result) {
      return write(
          authorized, () -> result.apply(directory.createGroup(actor, space, command).id()));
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

    <T> Optional<T> remove(boolean group, Long id, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            if (group) {
              directory.deleteGroup(actor, space, id);
            } else {
              sessions.removeCurrent(actor, space, id);
            }
            return result.apply(id);
          });
    }

    <T> Optional<T> restore(ChatSpaceSessions.Restore command, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            sessions.restore(actor, space, command);
            return result.apply(command.sessionId());
          });
    }

    <T> Optional<T> inspectDelete(Long id, Function<ChatSpaceSessions.DeleteScope, T> result) {
      return write(authorized, () -> result.apply(sessions.inspectDelete(actor, space, id)));
    }

    <T> Optional<T> delete(ChatSpaceSessions.ConfirmedDelete command, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            sessions.deletePermanently(actor, space, command);
            return result.apply(command.sessionId());
          });
    }
  }

  record SchedulePageRequest(@Nullable Long from, int limit) {}

  record SchedulePage(List<ChatSpaceScheduleDTO> items, @Nullable Long nextFrom) {}

  record ScheduleCreation(UUID key, ChatSpaceScheduleDraftDTO draft) {}

  Schedules schedules(Execution execution, BooleanSupplier authorized) {
    return new Schedules(execution, authorized);
  }

  final class Schedules {
    private final Long actor;
    private final Long space;
    private final BooleanSupplier authorized;

    private Schedules(Execution execution, BooleanSupplier authorized) {
      actor = execution.actor();
      space = execution.space();
      this.authorized = authorized;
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
      BooleanSupplier admitted =
          () -> Boolean.TRUE.equals(reads.execute(status -> authorized.getAsBoolean()));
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

    <T> Optional<T> remove(Long id, LongSupplier version, Function<Long, T> result) {
      return write(
          authorized,
          () -> {
            schedules.delete(actor, id, version.getAsLong());
            return result.apply(id);
          });
    }
  }

  private <T> Optional<T> read(BooleanSupplier authorized, Supplier<T> command) {
    return reads.execute(
        status -> authorized.getAsBoolean() ? Optional.of(command.get()) : Optional.empty());
  }

  private <T> Optional<T> write(BooleanSupplier authorized, Supplier<T> command) {
    if (!authorized.getAsBoolean()) {
      return Optional.empty();
    }
    return writes.execute(
        status -> {
          T result = command.get();
          // Product locks can outlive the source execution. Check the latest committed state in
          // a fresh, consistent snapshot, not the READ COMMITTED product transaction.
          if (!Boolean.TRUE.equals(reads.execute(ignored -> authorized.getAsBoolean()))) {
            status.setRollbackOnly();
            return Optional.empty();
          }
          return Optional.of(result);
        });
  }
}
