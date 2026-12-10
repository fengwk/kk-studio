package fun.fengwk.kkstudio.web.cluster;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.websocket.server.JettyWebSocketServerContainer;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthenticationException;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests;
import fun.fengwk.kkstudio.platform.cluster.ClusterMuxCarrier;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;

/** The internal binary-only WebSocket upgrade on the registered HTTPS origin. */
@Controller
public final class ClusterMuxWebSocketController {
  private final NodeMuxConnections connections;

  public ClusterMuxWebSocketController(NodeMuxConnections connections) {
    this.connections = connections;
  }

  @GetMapping(NodeMuxConnections.PATH)
  public void upgrade(HttpServletRequest request, HttpServletResponse response) throws IOException {
    // Use the effective request from the existing trusted proxy boundary, not raw headers.
    if (!request.isSecure()
        || !"https".equals(request.getScheme())
        || !"GET".equals(request.getMethod())
        || !"websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST);
      return;
    }
    var container = JettyWebSocketServerContainer.getContainer(request.getServletContext());
    if (container == null) {
      container = JettyWebSocketServerContainer.ensureContainer(request.getServletContext());
    }
    boolean upgraded =
        container.upgrade(
            (upgradeRequest, upgradeResponse) -> {
              NodeMuxConnections.Admission admission;
              try {
                admission =
                    connections.admit(
                        request.getServerName(),
                        request.getServerPort(),
                        ClusterInternalRequests.canonicalPath(request),
                        ClusterInternalRequests.authHeaders(request));
              } catch (IOException | ClusterInternalAuthenticationException denied) {
                upgradeResponse.setStatusCode(HttpServletResponse.SC_FORBIDDEN);
                return null;
              }
              if (admission == null) {
                upgradeResponse.setStatusCode(HttpServletResponse.SC_CONFLICT);
                return null;
              }
              return new Socket(admission);
            },
            request,
            response);
    if (!upgraded && !response.isCommitted() && response.getStatus() == HttpServletResponse.SC_OK) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST);
    }
  }

  /** Public for Jetty's listener method handles. */
  public static final class Socket implements Session.Listener {
    private final NodeMuxConnections.Admission admission;
    private ClusterMuxCarrier carrier;
    private Session session;

    Socket(NodeMuxConnections.Admission admission) {
      this.admission = admission;
    }

    @Override
    public void onWebSocketOpen(Session session) {
      this.session = session;
      session.setMaxBinaryMessageSize(ClusterMuxCarrier.MAX_BUFFER);
      carrier =
          new ClusterMuxCarrier(
              data -> {
                CompletableFuture<Void> sent = new CompletableFuture<>();
                session.sendBinary(
                    data, Callback.from(() -> sent.complete(null), sent::completeExceptionally));
                return sent;
              },
              () -> session.close(StatusCode.NORMAL, "Cluster Mux ended", Callback.NOOP));
      admission.attach(carrier);
      session.demand();
    }

    @Override
    public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
      boolean receive = carrier.receive(payload);
      callback.succeed();
      if (receive) {
        session.demand();
      }
    }

    @Override
    public void onWebSocketText(String message) {
      carrier.close();
    }

    @Override
    public void onWebSocketClose(int code, String reason) {
      if (carrier != null) {
        carrier.close();
      }
    }

    @Override
    public void onWebSocketError(Throwable error) {
      if (carrier != null) {
        carrier.close();
      }
    }
  }
}
