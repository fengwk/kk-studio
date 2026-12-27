package fun.fengwk.kkstudio.harness.builtin.port.store;

import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Builtin 模型私表的事务内视图，不开启事务，也不提供公共存储操作。 */
public interface BuiltinStore {

  Optional<GenerationAttempt> generationAttempt(
      UUID threadId, UUID turnStartEntryId, UUID headEntryId);

  Optional<ModelInvocation> findModelInvocation(UUID id);

  Optional<ModelInvocation> lockModelInvocation(UUID id);

  Optional<ModelInvocation> findModelInvocationByTurn(UUID threadId, UUID turnStartEntryId);

  /** 按 id 升序读取 Thread 的私有记录，供深删锁定与清理。 */
  List<ModelInvocation> findModelInvocationsByThread(UUID threadId);

  void insertModelInvocation(ModelInvocation invocation);

  void updateModelInvocation(ModelInvocation invocation);

  void deleteModelInvocation(UUID modelInvocationId);
}
