package fun.fengwk.kkstudio.harness.runtime;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessTransaction;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryState;
import fun.fengwk.kkstudio.harness.spi.store.CommandStore;
import fun.fengwk.kkstudio.harness.spi.store.EntryStore;

import java.util.ArrayList;
import java.util.List;

final class ActivityReadStore extends InMemoryHarnessStore {
  final List<Long> heads = new ArrayList<>();
  int paths;
  int queues;

  @Override
  protected InMemoryHarnessTransaction createTransaction(InMemoryState state) {
    var tx = spy(super.createTransaction(state));
    var entries = tx.entries();
    var tracked = mock(EntryStore.class, delegatesTo(entries));
    doAnswer(
            call -> {
              Long head = call.getArgument(0);
              heads.add(head);
              return entries.loadCurrent(head);
            })
        .when(tracked)
        .loadCurrent(anyLong());
    doAnswer(
            call -> {
              paths++;
              return entries.loadPath(call.getArgument(0));
            })
        .when(tracked)
        .loadPath(anyLong());
    doReturn(tracked).when(tx).entries();
    var commands = tx.commands();
    var counted = mock(CommandStore.class, delegatesTo(commands));
    doAnswer(
            call -> {
              queues++;
              return commands.listQueued(call.getArgument(0));
            })
        .when(counted)
        .listQueued(anyLong());
    doReturn(counted).when(tx).commands();
    return tx;
  }
}
