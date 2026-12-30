package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelPricingCodec;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

class PricingCompilerTest {
  @Test
  void boundsCartesianProductsBeforeCheckingForOverlaps() {
    PricingBranch any = new PricingBranch(null, null, null);
    var left = Collections.nCopies(16, any);
    var right = Collections.nCopies(8, any);
    assertEquals(128, PricingBranch.combineBranches(List.of(left, right), true).size());
    var extra = Collections.nCopies(9, any);
    var error =
        assertThrows(
            CatalogPriceException.class,
            () -> PricingBranch.combineBranches(List.of(left, extra), true));
    assertTrue(error.getMessage().contains("pricing condition branch budget exceeded"));
  }

  @Test
  void limitsExpandedRulesEvenForOneSourceMultiplier() {
    assertEquals(128, tierRules(128));
    var error = assertThrows(CatalogPriceException.class, () -> tierRules(129));
    assertTrue(error.getMessage().contains("pricing rule budget exceeded"));
  }

  private static int tierRules(int count) {
    var tiers = IntStream.range(0, count).mapToObj(i -> "\"tier-" + i + "\"").toList();
    var cost =
        CatalogJson.parse(
            """
        {"text":{},"multipliers":[{"factor":2,"when":{"service_tier":{"in":%s}}}]}
        """
                .formatted(tiers));
    return ModelsDevPricingParser.parse(cost, new ArrayList<>()).getRules().size();
  }

  @Test
  void compilesDateDefinitionsDirectlyFromSourceMultipliers() {
    var base = new ModelRateSetDTO();
    base.setInput(new BigDecimal("10"));
    base.setOutput(new BigDecimal("20"));
    base.setCacheRead(BigDecimal.ZERO);
    base.setCacheWrite(BigDecimal.ZERO);
    base.setCacheWriteByTtl(Map.of());
    var multipliers =
        List.of(
            new PricingCompiler.SourceMultiplier(
                new PricingBranch.DateRange(LocalDate.parse("2026-01-01"), null),
                List.of(),
                null,
                new PricingCompiler.Factor(new BigDecimal("0.5"), null, null, null, null, null)));
    var pricing = PricingCompiler.compile(base, List.of(), multipliers);
    assertEquals(new BigDecimal("10"), pricing.getBase().getInput());
    assertEquals(1, pricing.getChanges().size());
    var change = pricing.getChanges().getFirst();
    assertEquals("2026-01-01", change.getFrom());
    assertEquals(new BigDecimal("5.0"), change.getBase().getInput());
    assertEquals(new BigDecimal("10.0"), change.getBase().getOutput());
  }

  @Test
  void ttlOverrideReplacesEarlierScalarOnlyInItsContextRange() {
    var cost =
        CatalogJson.parse(
            """
        {"text":{"input":{
          "cache":{"write":{"5m":2,"1h":3}},
          "overrides":[
            {"when":{"context":{"gt":100}},"cache":{"write":7}},
            {"when":{"context":{"gt":200}},"cache":{"write":{"5m":4}}}
          ]
        }}}
        """);
    var pricing =
        ModelPricingCodec.parsePricing(ModelsDevPricingParser.parse(cost, new ArrayList<>()));

    var scalarUsage = new ModelUsage(100, 0, 0, 100, Map.of(3600L, 100L), null, null);
    assertEquals(
        new BigDecimal("0.0007"),
        ModelCost.calculate(pricing, scalarUsage, null, null).cacheWrite());

    var knownTtl = new ModelUsage(101, 0, 0, 100, Map.of(300L, 100L), null, null);
    assertEquals(
        new BigDecimal("0.0004"), ModelCost.calculate(pricing, knownTtl, null, null).cacheWrite());
    var unknownTtl = new ModelUsage(101, 0, 0, 100, Map.of(3600L, 100L), null, null);
    assertNull(ModelCost.calculate(pricing, unknownTtl, null, null));
    var noTtl = new ModelUsage(101, 0, 0, 100, Map.of(), null, null);
    assertNull(ModelCost.calculate(pricing, noTtl, null, null));
  }

  @Test
  void doesNotImportTtlOverrideWhenRangeCannotClearBaseScalar() {
    var candidate =
        new ModelsDevCatalogParser()
            .parse(
                """
            {"fixture":{"models":{"test":{"cost":{"text":{"input":{
              "cache":{"write":7},
              "overrides":[
                {"when":{"context":{"gt":100}},"cache":{"write":{"5m":4}}}
              ]
            }}}}}}}
            """)
            .getFirst();
    assertNull(candidate.getPricing());
    assertTrue(
        candidate.getSupportIssues().stream()
            .anyMatch(issue -> issue.contains("base cache write rate")));
  }

  @Test
  void leavesExactDecimalProductForContractValidationRatherThanRounding() {
    var cost =
        CatalogJson.parse(
            """
        {"text":{"input":{"price":0.123456789012345679}},"multipliers":[{"factor":0.5,"when":{}}]}
        """);
    var pricing = ModelsDevPricingParser.parse(cost, new ArrayList<>());
    assertEquals("0.0617283945061728395", pricing.getBase().getInput().toPlainString());
    var error =
        assertThrows(CatalogPriceException.class, () -> CatalogPricingValidator.validate(pricing));
    assertTrue(error.getMessage().contains("scale must not exceed 18"));
  }
}
