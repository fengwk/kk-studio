package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.ModelCatalogFixtures.assertDecimal;
import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.ModelCatalogFixtures.index;
import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.ModelCatalogFixtures.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelPricing;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogCandidateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingRuleDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelPricingCodec;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** models.dev 的真实目录字段与固定定价规则之间的精确转换边界。 */
class ModelsDevCatalogParserTest {

  private final ModelsDevCatalogParser parser = new ModelsDevCatalogParser();

  /** 目录响应中的超范围数字与畸形 JSON 一样按无效目录拒绝。 */
  @Test
  void rejectsOutOfRangeNumbersAsMalformedCatalogJson() {
    CatalogPriceException malformed =
        assertThrows(CatalogPriceException.class, () -> parser.parse("{"));
    for (String literal : new String[] {"1e99999999999", "-1e-99999999999"}) {
      CatalogPriceException error =
          assertThrows(
              CatalogPriceException.class, () -> parser.parse("{\"value\":" + literal + "}"));
      assertEquals(malformed.getClass(), error.getClass());
      assertEquals(malformed.getMessage(), error.getMessage());
      assertEquals("catalog response is not valid JSON", error.getMessage());
    }
  }

  /** 具体媒体类型归入所属模态且不重复；无法归类的值只报告问题，不影响其余能力。 */
  @Test
  void mapsMediaTypesToTheirInputModality() {
    ModelCatalogCandidateDTO candidate =
        index(
                parser.parse(
                    """
                    {"p": {"id": "p", "name": "P", "models": {"m": {"id": "m", "name": "M",
                      "cost": {"text": {"input": {"price": 1}, "output": {"price": 2}}},
                      "modalities": {"input": ["text", "image/jpeg", "IMAGE/PNG", "image", "audio/wav",
                        "video/mp4", "application/pdf", "application/zip"]}}}}}
                    """))
            .get("p/m");
    assertEquals(
        List.of(
            ModelInputModality.TEXT,
            ModelInputModality.IMAGE,
            ModelInputModality.AUDIO,
            ModelInputModality.VIDEO,
            ModelInputModality.DOCUMENT),
        candidate.getAbilities().getInputModalities());
    assertEquals(
        List.of("unsupported input modality: application/zip"), candidate.getSupportIssues());
  }

  @Test
  void keepsValidLimitsWhenOneFieldIsInvalid() {
    String json =
        """
        {"p":{"id":"p","name":"P","models":{"m":{"id":"m","name":"M",
        "cost":{"text":{"input":{"price":1},"output":{"price":2}}},
        "limit":{%s}}}}}
        """;
    assertNull(index(parser.parse(json.formatted(""))).get("p/m").getLimit());
    for (String field : List.of("input", "output", "context")) {
      String values =
          "\"context\":100,\"input\":80,\"output\":20"
              .replace("\"" + field + "\":", "\"" + field + "\":-");
      var candidate = index(parser.parse(json.formatted(values))).get("p/m");
      assertEquals(
          List.of("limit." + field + " must be a non-negative integer"),
          candidate.getSupportIssues());
      var limit = candidate.getLimit();
      assertNotNull(limit);
      assertEquals(field.equals("context") ? null : Integer.valueOf(100), limit.getContext());
      assertEquals(field.equals("input") ? null : Integer.valueOf(80), limit.getInput());
      assertEquals(field.equals("output") ? null : Integer.valueOf(20), limit.getOutput());
    }
  }

  @Test
  void mapsContextRangesTierTimeAndPerItemDecimalFactorsExactly() {
    Map<String, ModelCatalogCandidateDTO> candidates =
        index(parser.parse(resource("models-dev-pricing-exact.json")));
    ModelCatalogCandidateDTO candidate = candidates.get("fixture/exact-ranges-and-factors");
    assertNotNull(candidate.getPricing());

    ModelPricingDTO pricing = candidate.getPricing();
    assertDecimal("2", pricing.getBase().getInput());
    assertDecimal("5", pricing.getBase().getOutput());
    assertEquals(5, pricing.getRules().size());

    ModelPricingRuleDTO range = rule(pricing, "input_token_range");
    assertEquals(101, range.getMinInputTokens());
    assertNull(range.getMaxInputTokensExclusive());
    assertDecimal("4", range.getInput());
    assertDecimal("10", range.getOutput());

    List<ModelPricingRuleDTO> tiers =
        pricing.getRules().stream()
            .filter(candidateRule -> "service_tier_multiplier".equals(candidateRule.getType()))
            .toList();
    assertEquals(
        List.of("flex", "priority"),
        tiers.stream().map(ModelPricingRuleDTO::getServiceTier).toList());
    ModelPricingRuleDTO tier = tiers.get(1);
    assertDecimal("1", tier.getFactor());
    assertDecimal("2", tier.getInputFactor());
    assertDecimal("5", tier.getOutputFactor());
    assertDecimal("3", tier.getCacheReadFactor());
    assertDecimal("4", tier.getCacheWriteFactor());
    assertDecimal("6", tier.getReasoningFactor());

    ModelPricingRuleDTO time = rule(pricing, "time_multiplier");
    assertEquals("01:00", time.getStart());
    assertEquals("03:00", time.getEnd());
    assertEquals("UTC", time.getTimezone());
    assertEquals(List.of(1), time.getWeekdays());
    assertTrue(
        pricing.getRules().stream()
            .filter(candidateRule -> "time_multiplier".equals(candidateRule.getType()))
            .anyMatch(candidateRule -> List.of(3).equals(candidateRule.getWeekdays())));
    assertDecimal("0.333333333333333333", time.getFactor());

    // These are the same range-then-tier semantics consumed by runtime costing.
    ModelPricing modelPricing = ModelPricingCodec.parsePricing(pricing);
    ModelCost cost =
        ModelCost.calculate(
            modelPricing,
            new ModelUsage(101, 10, 0, 0, Map.of(), null, null),
            Instant.parse("2026-11-24T12:00:00Z"),
            "priority");
    assertDecimal("0.000808", cost.input());
    assertDecimal("0.0005", cost.output());
  }

  @Test
  void importsARealModelsDevTierMultiplierAndTtlRates() {
    ModelCatalogCandidateDTO opus =
        index(parser.parse(resource("models-dev-claude-opus-5-5.json")))
            .get("anthropic/claude-opus-5-5");
    assertNotNull(opus.getPricing());
    assertTrue(
        opus.getSupportIssues().stream()
            .anyMatch(issue -> issue.contains("ignored region multiplier")));
    assertDecimal("4", opus.getPricing().getBase().getInput());
    assertDecimal("20", opus.getPricing().getBase().getOutput());
    assertDecimal("5", opus.getPricing().getBase().getCacheWriteByTtl().get("300"));
    assertEquals(1, opus.getPricing().getRules().size());
    ModelPricingRuleDTO fast = opus.getPricing().getRules().get(0);
    assertEquals("service_tier_multiplier", fast.getType());
    assertEquals("fast", fast.getServiceTier());
    assertDecimal("2", fast.getFactor());
  }

  @Test
  void importsLunaWithoutApplyingTheBatchDiscountToOrdinaryRequests() {
    ModelCatalogCandidateDTO luna =
        index(parser.parse(resource("models-dev-gpt-6-luna.json"))).get("openai/gpt-6-luna");
    assertNotNull(luna.getPricing());
    assertEquals(
        List.of(
            "non-token cost is not included: web_search",
            "ignored region multiplier",
            "ignored cost.multipliers[3] with unknown pricing condition(s): batch; estimated costs may differ from upstream"),
        luna.getSupportIssues());
    ModelPricingDTO imported = luna.getPricing();
    assertDecimal("0.10", imported.getBase().getInput());
    assertDecimal("0.50", imported.getBase().getOutput());

    // Count uncached, cache-read and both TTL writes toward the 272,000-token boundary.
    ModelPricing pricing = ModelPricingCodec.parsePricing(imported);
    Instant requestTime = Instant.parse("2026-12-01T12:00:00Z");
    Map<Long, Long> ttlWrites = Map.of(1800L, 500L, 43200L, 500L);
    ModelUsage atThreshold = new ModelUsage(270_000, 100_000, 1000, 1000, ttlWrites, null, null);
    ModelUsage aboveThreshold = new ModelUsage(270_001, 100_000, 1000, 1000, ttlWrites, null, null);
    ModelCost ordinary = ModelCost.calculate(pricing, atThreshold, requestTime, "default");
    assertDecimal("0.027", ordinary.input());
    assertDecimal("0.05", ordinary.output());
    assertDecimal("0.00001", ordinary.cacheRead());
    assertDecimal("0.0001875", ordinary.cacheWrite());
    ModelCost longContext = ModelCost.calculate(pricing, aboveThreshold, requestTime, "default");
    assertDecimal("0.0540002", longContext.input());
    assertDecimal("0.075", longContext.output());
    assertDecimal("0.00002", longContext.cacheRead());
    assertDecimal("0.000375", longContext.cacheWrite());
    assertDecimal(
        "0.10", ModelCost.calculate(pricing, atThreshold, requestTime, "priority").output());
    assertDecimal("0.025", ModelCost.calculate(pricing, atThreshold, requestTime, "flex").output());
  }

  @Test
  void skipsWholeRulesWithNestedUnknownConditionsAndKeepsFollowingRules() {
    ModelCatalogCandidateDTO candidate =
        index(parser.parse(resource("models-dev-pricing-exclusions.json")))
            .get("fixture/nested-unknown-conditions");
    assertNotNull(candidate.getPricing());
    assertEquals(2, candidate.getSupportIssues().size());
    assertTrue(candidate.getSupportIssues().get(0).contains("cost.text.output.overrides[0]"));
    assertTrue(candidate.getSupportIssues().get(1).contains("cost.multipliers[0]"));
    assertTrue(candidate.getSupportIssues().stream().allMatch(issue -> issue.contains("batch")));

    // The first branch of each skipped OR would match. Only the later rules may change the price.
    ModelPricing pricing = ModelPricingCodec.parsePricing(candidate.getPricing());
    ModelCost cost =
        ModelCost.calculate(
            pricing,
            new ModelUsage(1_000_000, 1_000_000, 0, 0, Map.of(), null, null),
            null,
            "priority");
    assertDecimal("2", cost.input());
    assertDecimal("4", cost.output());
    ModelCost longContext =
        ModelCost.calculate(
            pricing,
            new ModelUsage(1_000_001, 1_000_000, 0, 0, Map.of(), null, null),
            null,
            "priority");
    assertDecimal("8", longContext.output());
  }

  @Test
  void excludesIndependentFeesButRejectsMalformedTextPricing() {
    Map<String, ModelCatalogCandidateDTO> candidates =
        index(parser.parse(resource("models-dev-pricing-exclusions.json")));
    ModelCatalogCandidateDTO independent = candidates.get("fixture/independent-fee");
    assertNotNull(independent.getPricing());
    assertDecimal("2", independent.getPricing().getBase().getInput());
    assertDecimal("4", independent.getPricing().getBase().getOutput());
    assertTrue(independent.getPricing().getRules().isEmpty());
    assertTrue(independent.getSupportIssues().contains("non-token cost is not included: document"));
    assertTrue(
        independent.getSupportIssues().contains("non-token multiplier is not included: document"));

    // Neither a new fee nor an unknown condition excuses invalid recognized text data.
    assertRejected(
        candidates.get("fixture/negative-text-rate"), "cost.text.input.price must not be negative");
    assertRejected(
        candidates.get("fixture/negative-multiplier"), "factor.text must not be negative");
    assertRejected(
        candidates.get("fixture/malformed-known-condition"),
        "condition.service_tier requires equals or an in array");
  }

  @Test
  void schedulesDateRatesAndDateConditionedTierRulesAsCompleteDefinitions() {
    ModelPricingDTO pricing =
        index(parser.parse(resource("models-dev-pricing-exact.json")))
            .get("fixture/date-rate-and-tier-changes")
            .getPricing();
    assertDecimal("2", pricing.getBase().getInput());
    assertEquals(3, pricing.getChanges().size());
    assertEquals("2027-01-01", pricing.getChanges().get(0).getFrom());
    assertDecimal("2.5", pricing.getChanges().get(0).getBase().getInput());
    assertDecimal("7.5", pricing.getChanges().get(0).getBase().getOutput());
    assertTrue(pricing.getChanges().get(0).getRules().isEmpty());
    assertEquals("2027-02-01", pricing.getChanges().get(1).getFrom());
    assertEquals("2027-03-01", pricing.getChanges().get(2).getFrom());
    assertDecimal("2", pricing.getChanges().get(1).getRules().get(0).getFactor());
    assertDecimal("6", pricing.getChanges().get(2).getRules().get(0).getFactor());

    ModelPricing modelPricing = ModelPricingCodec.parsePricing(pricing);
    ModelCost cost =
        ModelCost.calculate(
            modelPricing,
            new ModelUsage(1_000_000, 0, 0, 0, Map.of(), null, null),
            Instant.parse("2027-02-15T12:00:00Z"),
            "priority");
    assertDecimal("5", cost.input());
  }

  @Test
  void mapsAllContextFeeOverridesAndExplicitReasoningNull() {
    ModelCatalogCandidateDTO candidate =
        index(parser.parse(resource("models-dev-pricing-exact.json")))
            .get("fixture/context-overrides-all-token-fees");
    assertNotNull(candidate.getPricing());

    ModelPricingRuleDTO range = rule(candidate.getPricing(), "input_token_range");
    assertEquals(101, range.getMinInputTokens());
    assertNull(range.getMaxInputTokensExclusive());
    assertDecimal("4", range.getInput());
    assertDecimal("10", range.getOutput());
    assertDecimal("0.75", range.getCacheRead());
    assertEquals(
        Map.of("300", new BigDecimal("1"), "3600", new BigDecimal("2")),
        range.getCacheWriteByTtl());
    assertTrue(range.isCacheWriteByTtlSpecified());
    assertTrue(range.isReasoningSpecified());
    assertNull(range.getReasoning());

    ModelPricing modelPricing = ModelPricingCodec.parsePricing(candidate.getPricing());
    ModelCost cost =
        ModelCost.calculate(
            modelPricing,
            new ModelUsage(1_000_000, 1_000_000, 0, 0, Map.of(), 500_000L, null),
            Instant.parse("2026-11-23T12:00:00Z"),
            null);
    assertDecimal("4", cost.input());
    assertDecimal("10", cost.output());
    assertDecimal("0", cost.reasoning());
  }

  @Test
  void combinesOverlappingTierAndUtcTimeFactorsExactly() {
    ModelPricingDTO pricing =
        index(parser.parse(resource("models-dev-pricing-exact.json")))
            .get("fixture/overlapping-tier-and-time-products")
            .getPricing();
    assertTrue(
        pricing.getRules().stream().anyMatch(rule -> "priority".equals(rule.getServiceTier())));
    ModelPricingRuleDTO tier =
        pricing.getRules().stream()
            .filter(rule -> "priority".equals(rule.getServiceTier()))
            .findFirst()
            .orElseThrow();
    assertDecimal("6", tier.getFactor());

    List<ModelPricingRuleDTO> times =
        pricing.getRules().stream()
            .filter(rule -> "time_multiplier".equals(rule.getType()))
            .toList();
    assertEquals(3, times.size());
    assertDecimal("0.5", timeFactor(times, "01:00", "02:00"));
    assertDecimal("0.1", timeFactor(times, "02:00", "03:00"));
    assertDecimal("0.2", timeFactor(times, "03:00", "04:00"));

    ModelCost cost =
        ModelCost.calculate(
            ModelPricingCodec.parsePricing(pricing),
            new ModelUsage(1_000_000, 0, 0, 0, Map.of(), null, null),
            Instant.parse("2026-11-23T02:30:00Z"),
            "priority");
    assertDecimal("0.6", cost.input());
  }

  @Test
  void normalizesDisjointAllAnyAndNotConditionBranches() {
    ModelPricingDTO pricing =
        index(parser.parse(resource("models-dev-pricing-exact.json")))
            .get("fixture/boolean-condition-normalization")
            .getPricing();
    assertEquals(1, pricing.getChanges().size());
    assertEquals("2028-01-01", pricing.getChanges().get(0).getFrom());

    List<ModelPricingRuleDTO> baseTiers =
        pricing.getRules().stream()
            .filter(rule -> "service_tier_multiplier".equals(rule.getType()))
            .toList();
    assertEquals(
        List.of("fast", "flex"),
        baseTiers.stream().map(ModelPricingRuleDTO::getServiceTier).toList());
    assertEquals(
        6,
        pricing.getRules().stream()
            .filter(rule -> "time_multiplier".equals(rule.getType()))
            .count());
    assertTrue(
        pricing.getRules().stream()
            .filter(rule -> "time_multiplier".equals(rule.getType()))
            .allMatch(rule -> rule.getStart().equals("00:00") && rule.getEnd().equals("24:00")));
    assertEquals(
        List.of("fast", "flex", "priority"),
        pricing.getChanges().get(0).getRules().stream()
            .filter(rule -> "service_tier_multiplier".equals(rule.getType()))
            .map(ModelPricingRuleDTO::getServiceTier)
            .toList());

    ModelCost cost =
        ModelCost.calculate(
            ModelPricingCodec.parsePricing(pricing),
            new ModelUsage(1_000_000, 0, 0, 0, Map.of(), null, null),
            Instant.parse("2028-01-05T12:00:00Z"),
            "flex");
    assertDecimal("12", cost.input());
  }

  @Test
  void rejectsJointAndOverlappingBooleanPriceConditionsAsWholePrices() {
    Map<String, ModelCatalogCandidateDTO> candidates =
        index(parser.parse(resource("models-dev-pricing-exact.json")));
    assertRejected(candidates.get("fixture/unrepresentable-joint-tier-time"));
    assertRejected(candidates.get("fixture/unrepresentable-overlapping-any"));
    assertRejected(candidates.get("fixture/unrepresentable-negated-tier"));
  }

  @Test
  void importsContextCacheFees() {
    Map<String, ModelCatalogCandidateDTO> candidates =
        index(parser.parse(resource("models-dev-pricing-exact.json")));
    ModelCatalogCandidateDTO cacheOverride =
        candidates.get("fixture/unrepresentable-cache-override");
    assertNotNull(cacheOverride.getPricing());
    ModelPricingRuleDTO cacheRange = rule(cacheOverride.getPricing(), "input_token_range");
    assertDecimal("4", cacheRange.getInput());
    assertDecimal("0.5", cacheRange.getCacheRead());

    // The real long-context price is imported as one complete multi-fee context range.
    ModelCatalogCandidateDTO databricks =
        index(parser.parse(resource("models-dev.json"))).get("databricks/databricks-gpt-5-6-sol");
    assertNotNull(databricks.getPricing());
    ModelPricingRuleDTO longContext = rule(databricks.getPricing(), "input_token_range");
    assertEquals(272001, longContext.getMinInputTokens());
    assertDecimal("8", longContext.getInput());
    assertDecimal("30", longContext.getOutput());
    assertDecimal("0.8", longContext.getCacheRead());
    assertDecimal("10", longContext.getCacheWrite());
  }

  @Test
  void importsSimpleTokenAndTtlPricesAndSkipsUnknownOverrides() {
    Map<String, ModelCatalogCandidateDTO> candidates =
        index(parser.parse(resource("models-dev.json")));
    ModelCatalogCandidateDTO sonnet = candidates.get("opencode/claude-sonnet-4-6");
    assertNotNull(sonnet.getPricing());
    assertDecimal("3.75", sonnet.getPricing().getBase().getCacheWriteByTtl().get("300"));
    assertDecimal("6", sonnet.getPricing().getBase().getCacheWriteByTtl().get("3600"));

    ModelCatalogCandidateDTO unknownOverride = candidates.get("opencode/unsupported-override");
    assertNotNull(unknownOverride.getPricing());
    assertDecimal("1", unknownOverride.getPricing().getBase().getInput());
    assertTrue(unknownOverride.getPricing().getRules().isEmpty());
    assertTrue(
        unknownOverride.getSupportIssues().stream().anyMatch(issue -> issue.contains("thinking")));
    assertRejected(
        candidates.get("opencode/character-priced"),
        "unsupported v2 price unit at cost.text.input.unit");
  }

  private static ModelPricingRuleDTO rule(ModelPricingDTO pricing, String type) {
    return pricing.getRules().stream()
        .filter(candidate -> type.equals(candidate.getType()))
        .findFirst()
        .orElseThrow();
  }

  private static BigDecimal timeFactor(List<ModelPricingRuleDTO> rules, String start, String end) {
    return rules.stream()
        .filter(rule -> start.equals(rule.getStart()) && end.equals(rule.getEnd()))
        .findFirst()
        .orElseThrow()
        .getFactor();
  }

  private static void assertRejected(ModelCatalogCandidateDTO candidate, String reason) {
    assertRejected(candidate);
    assertTrue(candidate.getSupportIssues().stream().anyMatch(issue -> issue.contains(reason)));
  }

  private static void assertRejected(ModelCatalogCandidateDTO candidate) {
    assertNull(candidate.getPricing());
    assertTrue(candidate.getSupportIssues() != null && !candidate.getSupportIssues().isEmpty());
  }
}
