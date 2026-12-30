package fun.fengwk.kkstudio.harness.builtin.port.store;

import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;

import java.util.List;
import java.util.Optional;

/** Builtin 模型私表的事务内视图，不开启事务，也不提供公共存储操作。 */
public interface BuiltinStore {

  Optional<GenerationAttempt> generationAttempt(
      Long threadId, Long turnStartEntryId, Long headEntryId);

  Optional<ModelInvocation> findModelInvocation(Long id);

  Optional<ModelInvocation> lockModelInvocation(Long id);

  Optional<ModelInvocation> findModelInvocationByTurn(Long threadId, Long turnStartEntryId);

  /** 按 id 升序读取 Thread 的私有记录，供深删锁定与清理。 */
  List<ModelInvocation> findModelInvocationsByThread(Long threadId);

  void insertModelInvocation(ModelInvocation invocation);

  void updateModelInvocation(ModelInvocation invocation);

  void deleteModelInvocation(Long modelInvocationId);
}
