package fun.fengwk.kkstudio.harness.local;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** LocalAgent's private rows. Public history and Work are written through the Harness. */
public interface LocalTurnStore {
  Optional<Turn> find(UUID id);

  Optional<Turn> lock(UUID id);

  List<Turn> forThread(UUID threadId);

  void insert(Turn turn);

  void authorize(UUID id, UUID daemonInstanceId, UUID routeGeneration);

  void accept(UUID id);

  void advance(UUID id, UUID epoch, long cursor, String nativeSessionId);

  void end(UUID id, UUID endEntryId, String terminalStatus);

  void deleteThread(UUID threadId);

  record Turn(
      UUID id,
      UUID sessionId,
      UUID threadId,
      UUID startEntryId,
      UUID environmentId,
      String frozenPlan,
      UUID daemonInstanceId,
      UUID routeGeneration,
      boolean accepted,
      UUID epoch,
      long cursor,
      String nativeSessionId,
      UUID endEntryId,
      String terminalStatus) {}
}
