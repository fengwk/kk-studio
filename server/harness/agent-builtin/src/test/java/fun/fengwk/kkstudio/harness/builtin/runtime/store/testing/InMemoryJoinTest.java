package fun.fengwk.kkstudio.harness.builtin.runtime.store.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.builtin.store.testing.InMemoryBuiltinHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.HarnessStoreJoinContract;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.List;
import java.util.UUID;

class InMemoryJoinTest extends HarnessStoreJoinContract {

  @Test
  void stopReceiptsFollowCreationTimeThenPostgresUuidOrder() {
    var store = new InMemoryBuiltinHarnessStore();
    Long thread = StoreTestSupport.seedThreadBaseline(store).threadId();
    var first = new UUID(0, 3);
    var second = new UUID(0, 2);
    var third = new UUID(0, 1);
    var last = new UUID(Long.MIN_VALUE, 4);
    var times =
        List.of(StoreTestSupport.T0, StoreTestSupport.T1, StoreTestSupport.T2, StoreTestSupport.T2);
    var requests = List.of(first, second, last, third);
    for (int i = 0; i < requests.size(); i++) {
      UUID request = requests.get(i);
      store.setNow(times.get(i));
      StoreTestSupport.inTransaction(
          store,
          tx -> {
            tx.threads().lock(thread).orElseThrow();
            var receipt =
                new StoppedThreadReceipt(
                    thread, request, null, 0, List.of(), JobCancelReason.USER, null, null);
            tx.stops().insertReceipts(thread, request, List.of(receipt));
          });
    }
    assertEquals(
        List.of(first, second, third, last),
        store.transaction(tx -> tx.stops().loadByThread(thread)).stream()
            .map(StoppedThreadReceipt::stopRequestId)
            .toList());
  }

  @Override
  protected HarnessStore createStore() {
    return new InMemoryBuiltinHarnessStore();
  }
}
