package fun.fengwk.kkstudio.platform.orchestration;

/** Publishes execution-scoped content into the current execution's managed host Temp. */
@FunctionalInterface
public interface ExecutionTempPublisher {
  /** Publishes bytes under a plain filename and returns the host-visible path. */
  String publish(ExecutionLookup.Execution execution, String name, byte[] content);
}
