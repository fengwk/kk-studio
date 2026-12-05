package fun.fengwk.kkstudio.platform.daemon.ide.testing;

import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamHeader;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Test exchange whose response metadata and byte directions are controlled by its peer. */
public final class FakeIdeExchange implements EnvironmentIdeStream.Exchange {
  private final IdeStreamOpen request;
  private final FakeIdeDataStream stream;
  private final CompletableFuture<IdeStreamResponse> response = new CompletableFuture<>();

  FakeIdeExchange(IdeStreamOpen request, FakeIdeDataStream stream) {
    this.request = request;
    this.stream = stream;
  }

  public IdeStreamOpen request() {
    return request;
  }

  public FakeIdeDataStream fakeStream() {
    return stream;
  }

  @Override
  public IdeStreamResponse readResponse() throws IOException {
    try {
      return response.get();
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted awaiting test response", error);
    } catch (ExecutionException error) {
      Throwable cause = error.getCause();
      if (cause instanceof IOException ioError) {
        throw ioError;
      }
      throw new IOException("test response failed", cause);
    }
  }

  @Override
  public CompletableFuture<ByteBuffer> read() {
    return stream.read().toCompletableFuture();
  }

  @Override
  public CompletableFuture<Void> write(ByteBuffer source) {
    return stream.write(source).toCompletableFuture();
  }

  @Override
  public CompletableFuture<Void> endOutput() {
    return stream.endOutput().toCompletableFuture();
  }

  public void respond(IdeStreamResponse response) {
    if (response == null || !this.response.complete(response)) {
      throw new IllegalStateException("IDE response already settled");
    }
  }

  public void failResponse(IOException failure) {
    response.completeExceptionally(failure);
    stream.close();
  }

  @Override
  public void close() {
    response.completeExceptionally(new IOException("IDE exchange closed"));
    stream.close();
  }

  public static IdeStreamResponse response(int status, Map<String, List<String>> headers) {
    return response(status, headers, false);
  }

  public static IdeStreamResponse websocketAccepted(Map<String, List<String>> headers) {
    return response(101, headers, true);
  }

  public static IdeStreamResponse response(
      int status, Map<String, List<String>> headers, boolean websocketAccepted) {
    IdeStreamResponse.Builder builder =
        IdeStreamResponse.newBuilder().setStatus(status).setWebsocketAccepted(websocketAccepted);
    headers.forEach(
        (name, values) ->
            builder.addHeaders(IdeStreamHeader.newBuilder().setName(name).addAllValues(values)));
    return builder.build();
  }
}
