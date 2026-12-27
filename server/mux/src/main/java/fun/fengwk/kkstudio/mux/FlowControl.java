package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.BATCH_CREDIT;
import static fun.fengwk.kkstudio.mux.MuxException.*;
import static fun.fengwk.kkstudio.mux.MuxSession.CONNECTION_WINDOW;

/** Window accounting under the session lock. Only dispatched frames restore receive credit. */
final class FlowControl {
  private static final int BATCH_WINDOW = 256 * 1024;
  private static final int BATCH_TIER = 2;
  private int sendWindow = CONNECTION_WINDOW;
  private int receiveWindow = CONNECTION_WINDOW;
  private int sendBatchWindow = BATCH_WINDOW;
  private int receiveBatchWindow = BATCH_WINDOW;

  boolean hasConnectionCredit() {
    return sendWindow > 0;
  }

  boolean canSend(MuxStream stream) {
    return stream.sendWindow > 0 && (stream.priority != BATCH_TIER || sendBatchWindow > 0);
  }

  int spend(MuxStream stream, int requested) {
    int size = Math.min(requested, Math.min(sendWindow, stream.sendWindow));
    if (stream.priority == BATCH_TIER) {
      size = Math.min(size, sendBatchWindow);
      sendBatchWindow -= size;
    }
    sendWindow -= size;
    stream.sendWindow -= size;
    return size;
  }

  void updateSendWindow(MuxStream stream, Frame frame) throws MuxException {
    if (frame.streamId() == 0) {
      int count = frame.intAt(0);
      if (frame.flags() == BATCH_CREDIT) {
        if (count > BATCH_WINDOW - sendBatchWindow) {
          throw flowError();
        }
        sendBatchWindow += count;
      }
      sendWindow = addWindow(sendWindow, count);
    } else {
      stream.sendWindow = addWindow(stream.sendWindow, frame.intAt(0));
    }
  }

  int receiveData(MuxStream stream, Frame frame) throws MuxException {
    int count = frame.body().length;
    // For retired streams the DATA header still carries the priority, including optimistic
    // DATA for OPENs refused before a stream was created.
    boolean batch = frame.priority() == BATCH_TIER;
    if (count > receiveWindow
        || (batch && count > receiveBatchWindow)
        || (stream != null && count > stream.receiveWindow)) {
      throw flowError();
    }
    if (stream != null) {
      stream.receiveWindow -= count;
    }
    receiveWindow -= count;
    if (batch) {
      receiveBatchWindow -= count;
    }
    return batch ? BATCH_CREDIT : 0;
  }

  void returnReceiveCredit(MuxStream stream, Frame update) {
    int count = update.intAt(0);
    if (update.streamId() == 0) {
      receiveWindow += count;
      if (update.flags() == BATCH_CREDIT) {
        receiveBatchWindow += count;
      }
    } else if (stream != null) {
      stream.receiveWindow += count;
    }
  }

  private static int addWindow(int available, int increment) throws MuxException {
    if (available > Integer.MAX_VALUE - increment) {
      throw flowError();
    }
    return available + increment;
  }

  private static MuxException flowError() {
    return new MuxException(FLOW_CONTROL_ERROR, "Window exceeded or overflowed");
  }
}
