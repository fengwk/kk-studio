package fun.fengwk.kkstudio.platform.daemon.transport;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeProbe;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.Executors;

class DaemonMuxControlChannelLocalTurnTest {
  @Test
  void localTurnControlUsesTheRealFramedMuxCapabilitiesStream() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      Socket daemonSocket = new Socket("127.0.0.1", listener.getLocalPort());
      Socket studioSocket = listener.accept();
      try (MuxSession daemon = MuxSession.plaintext(carrier(daemonSocket), true);
          MuxSession studio = MuxSession.plaintext(carrier(studioSocket), false);
          var timers = Executors.newSingleThreadScheduledExecutor()) {
        MuxStream daemonControl = daemon.open("capabilities", 0, new byte[0]);
        MuxStream studioControl = studio.accept();
        assertEquals("capabilities", studioControl.name());
        studioControl.acknowledge(new byte[0]);
        assertEquals(0, daemonControl.awaitAcknowledgment().length);

        DaemonMuxControlChannel channel =
            new DaemonMuxControlChannel(daemon, daemonControl, timers, false, daemon::close);
        try {
          LocalTurnControl control =
              LocalTurnControl.newBuilder()
                  .setTurnId("turn-control")
                  .setRequestId("request-control")
                  .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes("codex"))
                  .build();
          Envelope envelope =
              Envelope.newBuilder()
                  .setMessageType(MessageType.LOCAL_TURN_CONTROL)
                  .setEnvironmentId("11111111-2222-3333-4444-555555555555")
                  .setLocalTurnControl(control)
                  .build();
          assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(envelope));

          Envelope received = readControlFrame(studioControl.input());
          assertEquals(MessageType.LOCAL_TURN_CONTROL, received.getMessageType());
          assertEquals(control, received.getLocalTurnControl());
        } finally {
          channel.close();
        }
      }
    }
  }

  private static MuxTransport carrier(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    OutputStream out = socket.getOutputStream();
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return in;
      }

      @Override
      public OutputStream output() {
        return out;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }
}
