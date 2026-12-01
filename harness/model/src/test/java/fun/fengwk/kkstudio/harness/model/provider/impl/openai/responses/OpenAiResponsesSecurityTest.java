package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportException;

import java.nio.charset.StandardCharsets;

/** 验证 OpenAI Responses 提供方的安全防护规则。 */
class OpenAiResponsesSecurityTest {

  /** 验证 HTTP 异常固定文案不泄漏响应体、内部 transport message、请求凭证或底层 cause。 */
  @Test
  void test_sensitiveDataLeakGuards() {
    String fakeToken = "fake-token-123456";
    String internalUrl = "https://api.example.com/v1/responses";
    byte[] errorBody =
        ("{\"error\": {\"message\": \"Unauthorized for "
                + fakeToken
                + " at "
                + internalUrl
                + "\", \"code\": \"invalid_api_key\", \"request_id\": \"http-request-private\","
                + " \"cf_ray\": \"http-ray-private\"}}")
            .getBytes(StandardCharsets.UTF_8);

    TransportException transportEx =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "internal auth failure details",
            401,
            errorBody,
            false,
            null,
            new RuntimeException("secret underlying transport cause"));

    ProviderException pe = OpenAiResponsesErrorMapper.mapTransportException(transportEx);
    assertNotNull(pe);
    assertEquals("HTTP 401: " + OpenAiResponsesErrorMapper.MSG_AUTH, pe.getMessage());
    assertFalse(pe.getMessage().contains(fakeToken));
    assertFalse(pe.getMessage().contains(internalUrl));
    assertFalse(pe.getMessage().contains("http-request-private"));
    assertFalse(pe.getMessage().contains("http-ray-private"));
    assertNull(pe.providerErrorCode());
    assertNull(pe.metadata().requestId());
    assertNull(pe.metadata().cfRay());
    assertFalse(pe.getMessage().contains("internal auth failure details"));
    assertNull(pe.getCause());
  }
}
