package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.EMPTY;
import static fun.fengwk.kkstudio.mux.Frame.MAX_DATA;
import static fun.fengwk.kkstudio.mux.Frame.Type.*;
import static fun.fengwk.kkstudio.mux.MuxException.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/** Bounded control FIFO and byte-weighted DATA rotation. Access only under the session lock. */
final class SendScheduler {
  private static final int MAX_CONTROL = 1024;
  private static final int[] TIER_QUANTA = {8 * MAX_DATA, 4 * MAX_DATA, MAX_DATA};

  // An outbound OPEN carries a stream with no wire ID until the writer selects it.
  record Outbound(Frame frame, MuxStream opening) {}

  private final ArrayDeque<Outbound> control = new ArrayDeque<>();
  private final Map<Long, Frame> pendingCredits = new HashMap<>();
  private final LinkedHashSet<MuxStream> pendingData = new LinkedHashSet<>();
  private int tier;
  private int tierBudget = TIER_QUANTA[0];

  private final Condition changed;
  private final Consumer<IOException> shutdown;

  SendScheduler(Condition changed, Consumer<IOException> shutdown) {
    this.changed = changed;
    this.shutdown = shutdown;
  }

  boolean openingNext() {
    return !control.isEmpty() && control.getFirst().opening() != null;
  }

  Outbound pollControl() {
    Outbound queued = control.pollFirst();
    if (queued != null && queued.frame().type() == WINDOW_UPDATE) {
      Frame frame = queued.frame();
      pendingCredits.remove(creditKey(frame.streamId(), frame.flags()));
    }
    return queued;
  }

  void cancelOpen(MuxStream stream) {
    control.removeIf(queued -> queued.opening() == stream);
  }

  int queueData(MuxStream stream, byte[] bytes, int offset, int length) {
    // Keep one bounded chunk per stream; only the writer spends window credit.
    int count = Math.min(length, MAX_DATA);
    stream.pending = ByteBuffer.wrap(Arrays.copyOfRange(bytes, offset, offset + count));
    pendingData.add(stream);
    changed.signalAll();
    return count;
  }

  void discardData(MuxStream stream) {
    pendingData.remove(stream);
    stream.pending = null;
  }

  void clearData() {
    pendingData.clear();
  }

  void clearControls() {
    control.clear();
    pendingCredits.clear();
  }

  void replaceWithGoAway(Frame frame) {
    clearControls();
    control.add(new Outbound(frame, null));
    changed.signalAll();
  }

  Frame nextData(FlowControl flow) throws IOException {
    if (!flow.hasConnectionCredit()) {
      return null;
    }
    MuxStream selected = null;
    for (int visited = 0; visited < TIER_QUANTA.length; visited++) {
      for (MuxStream stream : pendingData) {
        if (stream.priority == tier && flow.canSend(stream)) {
          selected = stream;
          break;
        }
      }
      if (selected != null) {
        break;
      }
      advanceTier(); // An inactive or blocked tier does not bank its unused bytes.
    }
    if (selected == null) {
      return null;
    }
    pendingData.remove(selected);
    ByteBuffer pending = selected.pending;
    int size = flow.spend(selected, Math.min(tierBudget, pending.remaining()));
    tierBudget -= size;
    if (tierBudget == 0) {
      advanceTier();
    }
    int offset = pending.position();
    byte[] payload =
        size == pending.capacity()
            ? pending.array()
            : Arrays.copyOfRange(pending.array(), offset, offset + size);
    pending.position(offset + size);
    if (pending.hasRemaining()) {
      pendingData.add(selected); // Rotate behind other ready streams at this priority.
    } else {
      selected.pending = null;
      if (selected.localFin) {
        enqueue(Frame.control(FIN, selected.id, EMPTY));
      }
    }
    return new Frame(DATA, 0, selected.priority, selected.id, payload);
  }

  private void advanceTier() {
    tier = (tier + 1) % TIER_QUANTA.length;
    tierBudget = TIER_QUANTA[tier];
  }

  void removeQueuedStreamControls(int id) {
    // A retired stream cannot send a queued ACK or FIN, or need further stream credit.
    removeQueuedControls(streamId -> streamId == id);
  }

  void removeQueuedControls(IntPredicate matchesStream) {
    control.removeIf(
        queued -> {
          Frame frame = queued.frame();
          int id = frame.streamId();
          if (queued.opening() != null || id == 0 || !matchesStream.test(id)) {
            return false;
          }
          if (frame.type() == WINDOW_UPDATE) {
            pendingCredits.remove(creditKey(id, frame.flags()));
          }
          return true;
        });
  }

  void discardUnsentOpens(Consumer<MuxStream> retire) {
    control.removeIf(
        queued -> {
          if (queued.opening() == null) {
            return false;
          }
          retire.accept(queued.opening());
          return true;
        });
  }

  private static long creditKey(int id, int flags) {
    // Ordinary and batch connection credit must never be coalesced together.
    return ((long) id << 1) | flags;
  }

  void credit(int id, int flags, int amount) throws IOException {
    long key = creditKey(id, flags);
    Frame update = pendingCredits.get(key);
    if (update == null) {
      update =
          new Frame(WINDOW_UPDATE, flags, 0, id, ByteBuffer.allocate(4).putInt(amount).array());
      enqueue(update);
      pendingCredits.put(key, update);
    } else {
      // Queued frames are owned by the session lock until the writer dequeues them.
      ByteBuffer.wrap(update.body()).putInt(update.intAt(0) + amount);
    }
  }

  void enqueue(Frame frame) throws IOException {
    enqueue(new Outbound(frame, null));
  }

  void enqueue(Outbound queued) throws IOException {
    if (control.size() == MAX_CONTROL) {
      IOException failure = new MuxException(FLOW_CONTROL_ERROR, "Control queue overflow");
      shutdown.accept(failure);
      throw failure;
    }
    control.addLast(queued);
    changed.signalAll();
  }
}
