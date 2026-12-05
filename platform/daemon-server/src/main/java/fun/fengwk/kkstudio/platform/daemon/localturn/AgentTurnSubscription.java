package fun.fengwk.kkstudio.platform.daemon.localturn;

import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;

import java.io.IOException;

/** A verified event stream. Reading never ACKs; acknowledge only after durable consumer commit. */
public interface AgentTurnSubscription extends AutoCloseable {
  AgentTurnEvent readEvent() throws IOException;

  void acknowledge(long committedCursor) throws IOException;

  long receivedCursor();

  long acknowledgedCursor();

  @Override
  void close();
}
