package fun.fengwk.kkstudio.common.id;

/** Allocates a positive object ID in the deployment's shared ID space. */
@FunctionalInterface
public interface IdGenerator {
  long nextId();
}
