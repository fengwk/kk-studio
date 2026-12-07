package fun.fengwk.kkstudio.harness.builtin.store.testing;

import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryState;

import java.util.List;
import java.util.Optional;

/**
 * Builtin test Store that composes private models and group cooldowns over the runtime transaction
 * snapshot.
 *
 * <p>The two driver-private views share the core copy-on-write snapshot, rollback, database clock,
 * and lock ladder, but neither view is also a public Runtime transaction.
 */
public final class InMemoryBuiltinHarnessStore extends InMemoryHarnessStore {

  public InMemoryBuiltinHarnessStore() {
    super();
  }

  /** Seed the global id sequence for transaction and rollback tests. */
  public InMemoryBuiltinHarnessStore(long initialNextId) {
    super(initialNextId);
  }

  @Override
  protected InMemoryHarnessTransaction createTransaction(InMemoryState state) {
    return new BuiltinTransaction(state);
  }

  private final class BuiltinTransaction extends InMemoryHarnessTransaction {

    private final InMemoryBuiltinModelStore models;
    private final ModelGroupCooldowns cooldowns;

    private BuiltinTransaction(InMemoryState state) {
      super(InMemoryBuiltinHarnessStore.this, state);
      this.models = new InMemoryBuiltinModelStore(this);
      this.cooldowns = new InMemoryGroupCooldownView(this);
    }

    @Override
    public <T> T driverStorage(String driverId, Class<T> storageType) {
      if (!BuiltinExecution.DRIVER.equals(driverId)) {
        throw new IllegalArgumentException("Unknown Driver storage: " + driverId);
      }
      if (storageType == BuiltinStore.class) {
        return storageType.cast(models);
      }
      if (storageType == ModelGroupCooldowns.class) {
        return storageType.cast(cooldowns);
      }
      throw new IllegalArgumentException("Unknown Driver storage view: " + storageType.getName());
    }
  }

  private static final class InMemoryGroupCooldownView implements ModelGroupCooldowns {

    private final InMemoryHarnessTransaction tx;

    private InMemoryGroupCooldownView(InMemoryHarnessTransaction tx) {
      this.tx = tx;
    }

    @Override
    public boolean isCooling(
        String groupName, long groupVersion, String memberModelName, String memberVariant) {
      return InMemoryGroupCooldowns.isCooling(
          tx, groupName, groupVersion, memberModelName, memberVariant);
    }

    @Override
    public Optional<Guard> lock(
        String groupName, long groupVersion, String memberModelName, String memberVariant) {
      return Optional.of(
          cooldownUntil ->
              InMemoryGroupCooldowns.freeze(
                  tx, groupName, groupVersion, memberModelName, memberVariant, cooldownUntil));
    }
  }

  /** Return committed private model rows for test assertions. */
  public List<ModelInvocation> committedModelInvocations() {
    return super.transaction(
        tx -> {
          return ((BuiltinTransaction) tx).models.rows();
        });
  }
}
