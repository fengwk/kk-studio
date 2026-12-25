package fun.fengwk.kkstudio.harness.model.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.RequestLimitsPresets;

/**
 * 测试意图：锁定 RequestLimits 值类型的口径不变量（未知即缺省、正值校验）与预设按协议与官方域名匹配（Claude 直连、OpenAI 官方、Gemini
 * inline、其余端点全未知）。
 */
class RequestLimitsTest {

  @Test
  void unknownPresetCarriesNoValues() {
    RequestLimits unknown = RequestLimitsPresets.unknown();
    assertEquals(new RequestLimits(null, null, null), unknown);
  }

  @Test
  void rejectsNonPositiveValues() {
    assertThrows(IllegalArgumentException.class, () -> new RequestLimits(0L, null, null));
    assertThrows(IllegalArgumentException.class, () -> new ImageRequestLimits(-1L, null, null));
    assertThrows(IllegalArgumentException.class, () -> new DocumentRequestLimits(null, 0L));
  }

  @Test
  void anthropicPresetOnlyMatchesOfficialHost() {
    RequestLimits direct =
        RequestLimitsPresets.resolve(ProviderType.ANTHROPIC, "https://api.anthropic.com/v1");
    assertEquals(128_000_000L, direct.bodyMaxBytes());
    assertEquals(10_000_000L, direct.image().singleEncodedBytes());
    assertEquals(100, direct.image().maxCount());

    // 代理与私有网关全部未知
    RequestLimits proxied =
        RequestLimitsPresets.resolve(ProviderType.ANTHROPIC, "https://proxy.example.com/v1");
    assertEquals(new ImageRequestLimits(null, null, null), proxied.image());
    assertEquals(new DocumentRequestLimits(null, null), proxied.document());
    assertNull(proxied.bodyMaxBytes());
  }

  @Test
  void openAiPresetMatchesOfficialHostWithLessThanNormalized() {
    RequestLimits official =
        RequestLimitsPresets.resolve(ProviderType.OPENAI, "https://api.openai.com/v1");
    // 不推广为通用 body 限制
    assertNull(official.bodyMaxBytes());
    assertEquals(512_000_000L, official.image().totalBytes());
    assertEquals(1500, official.image().maxCount());
    // 官方「单个 < 50,000,000 bytes」归一为 49,999,999
    assertEquals(49_999_999L, official.document().singleRawBytes());
    assertEquals(50_000_000L, official.document().totalRawBytes());

    RequestLimits gateway =
        RequestLimitsPresets.resolve(ProviderType.OPENAI, "https://gateway.corp.internal/v1");
    assertEquals(new DocumentRequestLimits(null, null), gateway.document());
    assertEquals(new ImageRequestLimits(null, null, null), gateway.image());
    assertNull(gateway.bodyMaxBytes());
  }

  @Test
  void responsesPresetSharesOpenAiOfficialHost() {
    RequestLimits official =
        RequestLimitsPresets.resolve(ProviderType.OPENAI_RESPONSES, "https://api.openai.com/v1");
    assertEquals(512_000_000L, official.image().totalBytes());
  }

  @Test
  void geminiPresetMatchesGoogleInlineHost() {
    RequestLimits inline =
        RequestLimitsPresets.resolve(
            ProviderType.GOOGLE, "https://generativelanguage.googleapis.com/v1beta");
    assertEquals(20_000_000L, inline.bodyMaxBytes());
    assertEquals(new ImageRequestLimits(null, null, null), inline.image());

    RequestLimits mirror =
        RequestLimitsPresets.resolve(ProviderType.GOOGLE, "https://gemini.example-mirror.dev");
    assertEquals(new ImageRequestLimits(null, null, null), mirror.image());
    assertEquals(new DocumentRequestLimits(null, null), mirror.document());
    assertNull(mirror.bodyMaxBytes());
  }
}
