package fun.fengwk.kkstudio.harness.model.provider.impl;

import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.anthropic.AnthropicProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.gemini.GeminiProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat.OpenAiChatProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.ServerSentEvent;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** 经真实 {@link ModelProvider#stream} 入口驱动协议适配器的脚本化测试入口。 */
public final class ScriptedProvider {

  private static final String API_KEY = "scripted-test-key";

  private ScriptedProvider() {}

  /** 跑一次真实流式调用并返回记录到的全部回调。 */
  public static RecordingStreamHandler call(
      ProviderDescriptor descriptor, ProviderRequest request, ServerSentEvent... events) {
    ScriptedSseTransport transport = ScriptedSseTransport.events(events);
    RecordingStreamHandler handler = new RecordingStreamHandler();
    adapter(descriptor.type(), transport).create(descriptor).stream(request, handler);
    return handler;
  }

  /** 返回成功终态响应；适配器交付错误时抛出该 {@code ProviderException}。 */
  public static ProviderResponse respond(
      ProviderDescriptor descriptor, ProviderRequest request, ServerSentEvent... events) {
    RecordingStreamHandler handler = call(descriptor, request, events);
    if (!handler.errors().isEmpty()) {
      throw handler.errors().get(0);
    }
    if (handler.completions().size() != 1) {
      throw new AssertionError("expected one completion but got " + handler.completions().size());
    }
    return handler.completions().get(0).response();
  }

  /** 返回实际发往传输的请求体；发送前被拒绝时抛出适配器交付的 {@code ProviderException}。 */
  public static byte[] requestBody(ProviderDescriptor descriptor, ProviderRequest request) {
    ScriptedSseTransport transport = ScriptedSseTransport.events();
    RecordingStreamHandler handler = new RecordingStreamHandler();
    adapter(descriptor.type(), transport).create(descriptor).stream(request, handler);
    if (transport.requests().isEmpty()) {
      if (!handler.errors().isEmpty()) {
        throw handler.errors().get(0);
      }
      throw new AssertionError("request was neither sent nor rejected with an error");
    }
    return bodyBytes(transport.requests().get(0));
  }

  /** 同步读取 {@link HttpRequest} 请求体字节。 */
  public static byte[] bodyBytes(HttpRequest request) {
    var body = HttpResponse.BodySubscribers.ofByteArray();
    request
        .bodyPublisher()
        .orElseThrow()
        .subscribe(
            new Flow.Subscriber<>() {
              @Override
              public void onSubscribe(Flow.Subscription subscription) {
                body.onSubscribe(subscription);
              }

              @Override
              public void onNext(ByteBuffer buffer) {
                body.onNext(List.of(buffer));
              }

              @Override
              public void onError(Throwable error) {
                body.onError(error);
              }

              @Override
              public void onComplete() {
                body.onComplete();
              }
            });
    try {
      return body.getBody().toCompletableFuture().get(5, TimeUnit.SECONDS);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while reading request body", error);
    } catch (Exception error) {
      throw new AssertionError("failed to read request body", error);
    }
  }

  private static ProviderAdapter adapter(ProviderType type, HttpSseTransport transport) {
    return switch (type) {
      case OPENAI -> new OpenAiChatProviderAdapter(transport, API_KEY);
      case OPENAI_RESPONSES -> new OpenAiResponsesProviderAdapter(transport, API_KEY);
      case ANTHROPIC -> new AnthropicProviderAdapter(transport, API_KEY);
      case GOOGLE -> new GeminiProviderAdapter(transport, API_KEY);
    };
  }
}
