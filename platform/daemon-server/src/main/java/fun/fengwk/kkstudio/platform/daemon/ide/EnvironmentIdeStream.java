package fun.fengwk.kkstudio.platform.daemon.ide;

import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletionStage;

/** IDE application data stream bound to the identity of one daemon connection. */
public interface EnvironmentIdeStream {
  DaemonConnectionIdentity identity();

  /**
   * Opens one authorized HTTP or WebSocket stream. The request view and epoch come from control.
   */
  Exchange open(IdeStreamOpen request) throws IOException;

  /** One bidirectional stream; closing its output half leaves the input half available. */
  interface DataStream extends AutoCloseable {
    CompletionStage<ByteBuffer> read();

    CompletionStage<Void> write(ByteBuffer source);

    CompletionStage<Void> endOutput();

    @Override
    void close();
  }

  /** IDE stream with application response metadata. */
  interface Exchange extends DataStream {
    IdeStreamResponse readResponse() throws IOException;
  }
}
