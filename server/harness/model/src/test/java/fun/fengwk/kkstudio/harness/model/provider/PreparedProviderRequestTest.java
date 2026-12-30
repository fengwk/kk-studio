package fun.fengwk.kkstudio.harness.model.provider;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.limits.DocumentRequestLimits;
import fun.fengwk.kkstudio.harness.model.limits.ImageRequestLimits;
import fun.fengwk.kkstudio.harness.model.limits.RequestLimits;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/** 最终 body 计量与发送前限制检查：只检查已知限制，口径分别是 BODY、RAW 与 BASE64 字节。 */
class PreparedProviderRequestTest {

  /** 4 字节原图 → Base64 "AQIDBA==" 共 8 字节。 */
  private static final String IMAGE = "data:image/png;base64,AQIDBA==";

  /** 3 字节 PDF → Base64 "AQID" 共 4 字节。 */
  private static final String PDF = "data:application/pdf;base64,AQID";

  @Test
  void measuresBodyAndInlineMediaIncludingToolResults() {
    byte[] body = "{\"x\":1}".getBytes(StandardCharsets.UTF_8);
    ProviderRequest request =
        request(
            new ProviderMessage(
                ProviderMessageRole.USER,
                List.of(new ProviderTextBlock("hi"), new ProviderImageBlock("image/png", IMAGE))),
            new ProviderMessage(
                ProviderMessageRole.TOOL,
                List.of(
                    new ProviderToolResultBlock(
                        "c1",
                        "read",
                        List.of(new ProviderDocumentBlock("application/pdf", PDF)),
                        false,
                        "{}"))));

    PreparedProviderRequest prepared =
        PreparedProviderRequest.prepare(request, body, RequestLimitsPresets.unknown());

    assertArrayEquals(body, prepared.body());
    assertEquals(body.length, prepared.bodyBytes());
    assertMediaLimit(request, new ImageRequestLimits(7L, null, null));
    PreparedProviderRequest nestedDocument =
        PreparedProviderRequest.prepare(
            request,
            body,
            limits(null, ImageRequestLimits.UNKNOWN, new DocumentRequestLimits(2L, null)));
    assertEquals(
        ProviderErrorKind.MEDIA_LIMIT, nestedDocument.limitViolation().orElseThrow().kind());
    // 未知限制不做任何本地拒绝。
    assertTrue(prepared.limitViolation().isEmpty());
  }

  @Test
  void isolatesMeasuredAndSendableBodyFromCallerMutations() {
    byte[] input = {1, 2, 3};
    PreparedProviderRequest prepared =
        PreparedProviderRequest.prepare(request(), input, RequestLimitsPresets.unknown());

    input[0] = 4;
    byte[] firstRead = prepared.body();
    assertArrayEquals(new byte[] {1, 2, 3}, firstRead);
    firstRead[1] = 5;

    assertArrayEquals(new byte[] {1, 2, 3}, prepared.body());
  }

  @Test
  void bodyOverTheKnownLimitIsARequestBodyLimit() {
    PreparedProviderRequest prepared =
        PreparedProviderRequest.prepare(
            request(), new byte[11], limits(10L, ImageRequestLimits.UNKNOWN, null));

    assertEquals(ProviderErrorKind.REQUEST_BODY_LIMIT, prepared.limitViolation().get().kind());
    assertTrue(
        PreparedProviderRequest.prepare(
                request(), new byte[10], limits(10L, ImageRequestLimits.UNKNOWN, null))
            .limitViolation()
            .isEmpty(),
        "a body exactly at the limit is allowed");
  }

  @Test
  void imageCountAndSizeLimitsAreMediaLimits() {
    ProviderRequest twoImages =
        request(
            new ProviderMessage(
                ProviderMessageRole.USER,
                List.of(
                    new ProviderImageBlock("image/png", IMAGE),
                    new ProviderImageBlock("image/png", IMAGE))));

    assertMediaLimit(twoImages, new ImageRequestLimits(null, null, 1));
    // 单张 BASE64 8 字节；单张与合计均按 BASE64 字节计。
    assertMediaLimit(twoImages, new ImageRequestLimits(7L, null, null));
    // 合计按 BASE64 字节：2 × 8 = 16。
    assertMediaLimit(twoImages, new ImageRequestLimits(null, 15L, null));
    assertTrue(
        PreparedProviderRequest.prepare(
                twoImages, new byte[1], limits(null, new ImageRequestLimits(8L, 16L, 2), null))
            .limitViolation()
            .isEmpty());
  }

  @Test
  void documentRawLimitsAreMediaLimits() {
    ProviderRequest twoDocuments =
        request(
            new ProviderMessage(
                ProviderMessageRole.USER,
                List.of(
                    new ProviderDocumentBlock("application/pdf", PDF),
                    new ProviderDocumentBlock("application/pdf", PDF))));

    PreparedProviderRequest single =
        PreparedProviderRequest.prepare(
            twoDocuments,
            new byte[1],
            limits(null, ImageRequestLimits.UNKNOWN, new DocumentRequestLimits(2L, null)));
    assertEquals(ProviderErrorKind.MEDIA_LIMIT, single.limitViolation().get().kind());
    PreparedProviderRequest total =
        PreparedProviderRequest.prepare(
            twoDocuments,
            new byte[1],
            limits(null, ImageRequestLimits.UNKNOWN, new DocumentRequestLimits(null, 5L)));
    assertEquals(ProviderErrorKind.MEDIA_LIMIT, total.limitViolation().get().kind());
  }

  @Test
  void countsInlineBytesRegardlessOfMarkerCase() {
    for (String source :
        List.of(PDF, PDF.replace("base64", "BASE64"), PDF.replace("data:", "DATA:"))) {
      ProviderRequest document =
          request(
              new ProviderMessage(
                  ProviderMessageRole.USER,
                  List.of(new ProviderDocumentBlock("application/pdf", source))));
      RequestLimits exact =
          limits(null, ImageRequestLimits.UNKNOWN, new DocumentRequestLimits(3L, null));
      assertTrue(
          PreparedProviderRequest.prepare(document, new byte[1], exact).limitViolation().isEmpty());
      RequestLimits limit =
          limits(null, ImageRequestLimits.UNKNOWN, new DocumentRequestLimits(2L, null));
      assertEquals(
          ProviderErrorKind.MEDIA_LIMIT,
          PreparedProviderRequest.prepare(document, new byte[1], limit)
              .limitViolation()
              .orElseThrow()
              .kind());
    }
  }

  private static void assertMediaLimit(ProviderRequest request, ImageRequestLimits image) {
    PreparedProviderRequest prepared =
        PreparedProviderRequest.prepare(request, new byte[1], limits(null, image, null));
    assertEquals(ProviderErrorKind.MEDIA_LIMIT, prepared.limitViolation().get().kind());
  }

  private static RequestLimits limits(
      Long bodyMaxBytes, ImageRequestLimits image, DocumentRequestLimits document) {
    return new RequestLimits(bodyMaxBytes, image, document);
  }

  private static ProviderRequest request(ProviderMessage... messages) {
    List<ProviderMessage> all =
        messages.length == 0
            ? List.of(
                new ProviderMessage(ProviderMessageRole.USER, List.of(new ProviderTextBlock("hi"))))
            : List.of(messages);
    return new ProviderRequest(
        new ModelDescriptor(
            9007199254740998L,
            9007199254740997L,
            "m",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false),
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "system",
        all,
        List.of(),
        ProviderCacheControl.none());
  }
}
