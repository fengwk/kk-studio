package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

class InMemoryHarnessStoreTest {

  @Test
  void sharedIdSequenceDoesNotReissueIdsAfterRollback() {
    InMemoryHarnessStore store = new InMemoryHarnessStore(200L);
    assertEquals(201L, store.nextId());
    assertEquals(202L, store.transaction(HarnessStore.Transaction::nextId).longValue());
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  assertEquals(203L, tx.nextId());
                  assertEquals(204L, store.nextId());
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(205L, store.nextId());
  }
}
