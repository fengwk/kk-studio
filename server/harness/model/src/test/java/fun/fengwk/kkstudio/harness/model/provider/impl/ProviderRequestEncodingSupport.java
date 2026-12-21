package fun.fengwk.kkstudio.harness.model.provider.impl;

import fun.fengwk.kkstudio.harness.model.provider.ProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;

import java.lang.reflect.InvocationTargetException;

final class ProviderRequestEncodingSupport {
  private ProviderRequestEncodingSupport() {}

  static byte[] encode(
      ProviderAdapter adapter, ProviderRequest request, ProviderDescriptor descriptor) {
    String name =
        switch (adapter.providerType()) {
          case OPENAI -> "openai.chat." + "OpenAiChatRequestEncoder";
          case OPENAI_RESPONSES -> "openai.responses." + "OpenAiResponsesRequestEncoder";
          case ANTHROPIC -> "anthropic.AnthropicRequestEncoder";
          case GOOGLE -> "gemini.GeminiRequestEncoder";
        };
    try {
      Class<?> type = Class.forName("fun.fengwk.kkstudio.harness.model.provider.impl." + name);
      var constructor = type.getDeclaredConstructor();
      constructor.setAccessible(true);
      var method =
          type.getDeclaredMethod("encode", ProviderRequest.class, ProviderDescriptor.class);
      method.setAccessible(true);
      Object encoded = method.invoke(constructor.newInstance(), request, descriptor);
      var bytes = encoded.getClass().getDeclaredMethod("bodyUtf8Bytes");
      bytes.setAccessible(true);
      return (byte[]) bytes.invoke(encoded);
    } catch (InvocationTargetException error) {
      if (error.getCause() instanceof RuntimeException failure) {
        throw failure;
      }
      throw new AssertionError(error.getCause());
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }
}
