package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Single-hop HTTP data forwarding to the environment's owner over its typed NodeMux stream. */
@Slf4j
@Component
public class IdeRemoteDataPlaneForwarder {
  private final NodeMuxConnections nodeMuxConnections;

  @Autowired
  public IdeRemoteDataPlaneForwarder(NodeMuxConnections nodeMuxConnections) {
    this.nodeMuxConnections = Objects.requireNonNull(nodeMuxConnections, "nodeMuxConnections");
  }

  public void forwardDataHttp(
      HttpServletRequest request,
      HttpServletResponse response,
      ClusterOwnerRoute owner,
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery)
      throws IOException {
    forwardHttp(request, response, owner, environmentId, viewId, rawPathAndQuery);
  }

  public void forwardManagementHttp(
      HttpServletRequest request,
      HttpServletResponse response,
      ClusterOwnerRoute owner,
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery)
      throws IOException {
    forwardHttp(request, response, owner, environmentId, viewId, rawPathAndQuery);
  }

  private void forwardHttp(
      HttpServletRequest request,
      HttpServletResponse response,
      ClusterOwnerRoute owner,
      EnvironmentId environmentId,
      UUID viewId,
      String rawPathAndQuery)
      throws IOException {
    try {
      Objects.requireNonNull(owner, "owner");
      if (!IdeDataPaths.isSafeViewPath(rawPathAndQuery)) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_REQUEST);
        return;
      }
      String scheme = request.getScheme();
      String host = request.getServerName();
      int port = request.getServerPort();
      if (scheme == null || host == null || port < 1 || port > 65535) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_BAD_REQUEST);
        return;
      }
      Map<String, List<String>> headers =
          new LinkedHashMap<>(IdeDataHeaderPolicy.forwardRequestHeaders(request, false));
      String cookie = IdeBrowserSessionRegistry.sessionCookie(request);
      if (cookie != null) {
        headers.put("Cookie", List.of(IdeGatewayConstants.SESSION_COOKIE_NAME + "=" + cookie));
      }
      Enumeration<String> origins = request.getHeaders("Origin");
      String origin = origins != null && origins.hasMoreElements() ? origins.nextElement() : null;
      if (origins != null && origins.hasMoreElements()) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_FORBIDDEN);
        return;
      }
      IdeMuxHttpProtocol.Request metadata =
          new IdeMuxHttpProtocol.Request(
              environmentId,
              viewId,
              request.getMethod(),
              rawPathAndQuery,
              scheme,
              host,
              port,
              origin,
              Map.copyOf(headers));
      byte[] parameters = IdeMuxHttpProtocol.encodeRequest(metadata);
      try (NodeMuxConnections.Stream stream =
          nodeMuxConnections.open(
              owner.nodeInstanceId(),
              "ide-http",
              1,
              parameters,
              IdeGatewayConstants.DEFAULT_CONNECT_TIMEOUT)) {
        Thread deadline = IdeMuxHttpDeadline.start(stream);
        Thread upload = null;
        AtomicReference<IOException> uploadFailure = new AtomicReference<>();
        try {
          stream.mux().awaitAcknowledgment();
          OutputStream muxOutput = stream.mux().output();
          boolean hasBody =
              request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
          if (hasBody) {
            upload = startRequestUpload(request, muxOutput, stream, uploadFailure);
          } else {
            muxOutput.close();
          }

          DataInputStream muxInput = new DataInputStream(stream.mux().input());
          IdeMuxHttpProtocol.Response forwarded = IdeMuxHttpProtocol.readResponse(muxInput);
          boolean management = isManagementPath(rawPathAndQuery);
          response.setStatus(forwarded.status());
          for (Map.Entry<String, List<String>> header : forwarded.headers().entrySet()) {
            String lower = header.getKey().toLowerCase(Locale.ROOT);
            if (IdeDataHeaderPolicy.isHopByHop(lower)
                || "content-length".equals(lower)
                || (!management && "set-cookie".equals(lower))) {
              continue;
            }
            for (String value : header.getValue()) {
              if (!IdeDataHeaderPolicy.isValidHeaderValue(value)) {
                continue;
              }
              response.addHeader(header.getKey(), value);
            }
          }
          OutputStream out = response.getOutputStream();
          muxInput.transferTo(out);
          out.flush();
          awaitRequestUpload(upload, uploadFailure);
          stream.complete();
        } finally {
          deadline.interrupt();
          if (upload != null && upload.isAlive()) {
            upload.interrupt();
            stream.close();
          }
        }
      }
    } catch (Exception error) {
      if (error instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      log.info(
          "remote IDE HTTP forwarding failed; environmentId={}; viewId={}; exception={}",
          environmentId,
          viewId,
          error.getClass().getSimpleName());
      if (!response.isCommitted()) {
        IdeDataHeaderPolicy.sendError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      }
    }
  }

  private static Thread startRequestUpload(
      HttpServletRequest request,
      OutputStream muxOutput,
      NodeMuxConnections.Stream stream,
      AtomicReference<IOException> failure) {
    return Thread.startVirtualThread(
        () -> {
          try (InputStream body = request.getInputStream()) {
            body.transferTo(muxOutput);
            muxOutput.close();
          } catch (IOException error) {
            failure.set(error);
            try {
              stream.close();
            } catch (IOException closeError) {
              error.addSuppressed(closeError);
            }
          }
        });
  }

  private static void awaitRequestUpload(Thread upload, AtomicReference<IOException> failure)
      throws IOException, InterruptedException {
    if (upload != null) {
      upload.join(IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT.toMillis());
      if (upload.isAlive()) {
        throw new IOException("IDE HTTP request upload timed out");
      }
    }
    IOException error = failure.get();
    if (error != null) {
      throw error;
    }
  }

  private static boolean isManagementPath(String path) {
    return path.equals(IdeGatewayConstants.BOOTSTRAP_ENDPOINT)
        || path.equals(IdeGatewayConstants.SESSION_ENDPOINT)
        || path.startsWith(IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?")
        || path.startsWith(IdeGatewayConstants.SESSION_ENDPOINT + "?");
  }
}
