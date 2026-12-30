package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.CatalogPriceException.unsupportedRules;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingChangeDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingRuleDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingBranch.DateRange;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingBranch.TimeWindow;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Compiles normalized token prices into independent definitions for each change date. */
final class PricingCompiler {
  private PricingCompiler() {}

  static final int MAX_SOURCE_RULES = 128;

  static ModelPricingDTO compile(
      ModelRateSetDTO base, List<PricePatch> overrides, List<SourceMultiplier> multipliers) {
    ModelPricingDTO pricing = new ModelPricingDTO();
    List<InputRange> inputRules = new ArrayList<>();
    addInputRanges(overrides, base, inputRules);
    TreeSet<LocalDate> boundaries = new TreeSet<>();
    for (SourceMultiplier multiplier : multipliers) {
      if (multiplier.date() != null) {
        if (multiplier.date().from() != null) {
          boundaries.add(multiplier.date().from());
        }
        if (multiplier.date().until() != null) {
          boundaries.add(multiplier.date().until());
        }
      }
    }
    if (boundaries.size() > MAX_SOURCE_RULES) {
      throw unsupportedRules("date change budget exceeded");
    }
    ModelPricingDefinition initial = definition(base, inputRules, multipliers, LocalDate.MIN);
    pricing.setBase(initial.base());
    pricing.setRules(initial.rules());
    List<ModelPricingChangeDTO> changes = new ArrayList<>();
    for (LocalDate from : boundaries) {
      ModelPricingDefinition definition = definition(base, inputRules, multipliers, from);
      ModelPricingChangeDTO change = new ModelPricingChangeDTO();
      change.setFrom(from.toString());
      change.setBase(definition.base());
      change.setRules(definition.rules());
      changes.add(change);
    }
    pricing.setChanges(changes);
    return pricing;
  }

  /** Partitions all integer context boundaries, then replays patches in source order. */
  private static void addInputRanges(
      List<PricePatch> overrides, ModelRateSetDTO base, List<InputRange> rules) {
    if (overrides.isEmpty()) {
      return;
    }
    TreeSet<Integer> boundaries = new TreeSet<>();
    boundaries.add(0);
    for (PricePatch override : overrides) {
      boundaries.add(override.min());
      if (override.max() != null) {
        boundaries.add(override.max());
      }
    }
    List<Integer> starts = new ArrayList<>(boundaries);
    for (int i = 0; i < starts.size(); i++) {
      int start = starts.get(i);
      Integer end = i + 1 < starts.size() ? starts.get(i + 1) : null;
      RangeRates rates = RangeRates.from(base);
      for (PricePatch override : overrides) {
        if (start >= override.min() && (override.max() == null || start < override.max())) {
          rates = rates.apply(override);
        }
      }
      if (!rates.differsFrom(base)) {
        continue;
      }
      if (base.getCacheWrite() != null && rates.cacheWrite() == null) {
        // A null range rate inherits the base scalar instead of removing it.
        throw unsupportedRules("TTL override cannot clear the base cache write rate");
      }
      rules.add(new InputRange(start, end, rates));
    }
  }

  private record InputRange(int min, Integer max, RangeRates rates) {}

  private static ModelPricingDefinition definition(
      ModelRateSetDTO base,
      List<InputRange> inputRules,
      List<SourceMultiplier> multipliers,
      LocalDate date) {
    List<Factor> rateFactors = new ArrayList<>();
    Map<String, Factor> tierFactors = new LinkedHashMap<>();
    List<SourceMultiplier> timeMultipliers = new ArrayList<>();
    List<ModelPricingRuleDTO> rules = new ArrayList<>();
    for (SourceMultiplier multiplier : multipliers) {
      if (!active(multiplier.date(), date)) {
        continue;
      }
      if (multiplier.tiers().isEmpty() && multiplier.time() == null) {
        rateFactors.add(multiplier.factor());
      } else if (!multiplier.tiers().isEmpty()) {
        for (String tier : multiplier.tiers()) {
          tierFactors.merge(tier, multiplier.factor(), Factor::multiply);
        }
      } else {
        timeMultipliers.add(multiplier);
      }
    }
    for (InputRange range : inputRules) {
      rules.add(range.rates().toRule(range.min(), range.max(), rateFactors));
    }
    for (Map.Entry<String, Factor> entry : tierFactors.entrySet()) {
      if (entry.getValue().isIdentity()) {
        continue;
      }
      ModelPricingRuleDTO rule = new ModelPricingRuleDTO();
      rule.setType("service_tier_multiplier");
      rule.setServiceTier(entry.getKey());
      setFactors(rule, entry.getValue());
      rules.add(rule);
    }
    addDisjointTimeRules(timeMultipliers, rules);
    if (rules.size() > MAX_SOURCE_RULES) {
      throw unsupportedRules("pricing rule budget exceeded");
    }
    return new ModelPricingDefinition(scale(base, rateFactors), rules);
  }

  /**
   * Splits overlapping time multipliers by UTC weekday and minute, then multiplies each active set.
   */
  private static void addDisjointTimeRules(
      List<SourceMultiplier> multipliers, List<ModelPricingRuleDTO> rules) {
    if (multipliers.isEmpty()) {
      return;
    }
    TreeSet<String> boundaries = new TreeSet<>();
    for (SourceMultiplier multiplier : multipliers) {
      boundaries.add(multiplier.time().start());
      boundaries.add(multiplier.time().end());
    }
    List<String> points = new ArrayList<>(boundaries);
    for (int weekday = 1; weekday <= 7; weekday++) {
      TimeSegment pending = null;
      for (int index = 0; index + 1 < points.size(); index++) {
        String start = points.get(index);
        String end = points.get(index + 1);
        Factor combined = Factor.ONE;
        for (SourceMultiplier multiplier : multipliers) {
          TimeWindow window = multiplier.time();
          if ((window.weekdays().isEmpty() || window.weekdays().contains(weekday))
              && start.compareTo(window.start()) >= 0
              && start.compareTo(window.end()) < 0) {
            combined = combined.multiply(multiplier.factor());
          }
        }
        if (combined.isIdentity()) {
          if (pending != null) {
            addTimeRule(pending, weekday, rules);
            pending = null;
          }
          continue;
        }
        TimeSegment current = new TimeSegment(start, end, combined);
        if (pending != null
            && pending.end().equals(current.start())
            && pending.factor().equivalent(current.factor())) {
          pending = new TimeSegment(pending.start(), current.end(), pending.factor());
        } else {
          if (pending != null) {
            addTimeRule(pending, weekday, rules);
          }
          pending = current;
        }
      }
      if (pending != null) {
        addTimeRule(pending, weekday, rules);
      }
    }
  }

  private static void addTimeRule(
      TimeSegment segment, int weekday, List<ModelPricingRuleDTO> rules) {
    ModelPricingRuleDTO rule = new ModelPricingRuleDTO();
    rule.setType("time_multiplier");
    rule.setStart(segment.start());
    rule.setEnd(segment.end());
    rule.setTimezone("UTC");
    rule.setWeekdays(List.of(weekday));
    setFactors(rule, segment.factor());
    rules.add(rule);
  }

  private static boolean active(DateRange range, LocalDate date) {
    return range == null
        || (range.from() == null || !date.isBefore(range.from()))
            && (range.until() == null || date.isBefore(range.until()));
  }

  private static ModelRateSetDTO scale(ModelRateSetDTO source, List<Factor> factors) {
    ModelRateSetDTO result = new ModelRateSetDTO();
    result.setInput(scale(source.getInput(), factors, 0));
    result.setOutput(scale(source.getOutput(), factors, 1));
    result.setCacheRead(scale(source.getCacheRead(), factors, 2));
    result.setCacheWrite(scale(source.getCacheWrite(), factors, 3));
    result.setCacheWriteByTtl(scaleTtl(source.getCacheWriteByTtl(), factors));
    result.setReasoning(scale(source.getReasoning(), factors, 4));
    return result;
  }

  private static Map<String, BigDecimal> scaleTtl(
      Map<String, BigDecimal> rates, List<Factor> factors) {
    Map<String, BigDecimal> result = new LinkedHashMap<>();
    rates.forEach((ttl, rate) -> result.put(ttl, scale(rate, factors, 3)));
    return result;
  }

  private static BigDecimal scale(BigDecimal value, List<Factor> factors, int field) {
    if (value == null) {
      return null;
    }
    BigDecimal factor = BigDecimal.ONE;
    for (Factor sourceFactor : factors) {
      factor = factor.multiply(sourceFactor.forField(field));
    }
    return value.multiply(factor);
  }

  private static void setFactors(ModelPricingRuleDTO rule, Factor factors) {
    rule.setFactor(factors.factor());
    rule.setInputFactor(factors.input());
    rule.setOutputFactor(factors.output());
    rule.setCacheReadFactor(factors.cacheRead());
    rule.setCacheWriteFactor(factors.cacheWrite());
    rule.setReasoningFactor(factors.reasoning());
  }

  record PricePatch(
      int min,
      Integer max,
      boolean input,
      BigDecimal price,
      BigDecimal cacheRead,
      BigDecimal cacheWrite,
      Map<String, BigDecimal> cacheWriteByTtl,
      boolean cacheWriteByTtlSpecified,
      BigDecimal reasoning,
      boolean reasoningSpecified) {}

  private record RangeRates(
      BigDecimal input,
      BigDecimal output,
      BigDecimal cacheRead,
      BigDecimal cacheWrite,
      Map<String, BigDecimal> cacheWriteByTtl,
      BigDecimal reasoning) {

    static RangeRates from(ModelRateSetDTO rates) {
      return new RangeRates(
          rates.getInput(),
          rates.getOutput(),
          rates.getCacheRead(),
          rates.getCacheWrite(),
          rates.getCacheWriteByTtl(),
          rates.getReasoning());
    }

    RangeRates apply(PricePatch override) {
      return new RangeRates(
          override.input() && override.price() != null ? override.price() : input,
          !override.input() && override.price() != null ? override.price() : output,
          override.cacheRead() == null ? cacheRead : override.cacheRead(),
          override.cacheWriteByTtlSpecified() ? override.cacheWrite() : cacheWrite,
          override.cacheWriteByTtlSpecified() ? override.cacheWriteByTtl() : cacheWriteByTtl,
          override.reasoningSpecified() ? override.reasoning() : reasoning);
    }

    boolean differsFrom(ModelRateSetDTO rates) {
      return !same(input, rates.getInput())
          || !same(output, rates.getOutput())
          || !same(cacheRead, rates.getCacheRead())
          || !same(cacheWrite, rates.getCacheWrite())
          || !sameTtl(cacheWriteByTtl, rates.getCacheWriteByTtl())
          || !same(reasoning, rates.getReasoning());
    }

    ModelPricingRuleDTO toRule(int min, Integer max, List<Factor> factors) {
      ModelPricingRuleDTO rule = new ModelPricingRuleDTO();
      rule.setType("input_token_range");
      rule.setMinInputTokens(min);
      rule.setMaxInputTokensExclusive(max);
      rule.setInput(scale(input, factors, 0));
      rule.setOutput(scale(output, factors, 1));
      rule.setCacheRead(scale(cacheRead, factors, 2));
      rule.setCacheWrite(scale(cacheWrite, factors, 3));
      rule.setCacheWriteByTtl(scaleTtl(cacheWriteByTtl, factors));
      rule.setReasoning(scale(reasoning, factors, 4));
      return rule;
    }
  }

  private static boolean same(BigDecimal left, BigDecimal right) {
    return left == null ? right == null : right != null && left.compareTo(right) == 0;
  }

  private static boolean sameTtl(Map<String, BigDecimal> left, Map<String, BigDecimal> right) {
    Map<String, BigDecimal> leftRates = left == null ? Map.of() : left;
    Map<String, BigDecimal> rightRates = right == null ? Map.of() : right;
    if (!leftRates.keySet().equals(rightRates.keySet())) {
      return false;
    }
    for (String ttl : leftRates.keySet()) {
      if (!same(leftRates.get(ttl), rightRates.get(ttl))) {
        return false;
      }
    }
    return true;
  }

  private record TimeSegment(String start, String end, Factor factor) {}

  record SourceMultiplier(DateRange date, List<String> tiers, TimeWindow time, Factor factor) {}

  private record ModelPricingDefinition(ModelRateSetDTO base, List<ModelPricingRuleDTO> rules) {}

  record Factor(
      BigDecimal factor,
      BigDecimal input,
      BigDecimal output,
      BigDecimal cacheRead,
      BigDecimal cacheWrite,
      BigDecimal reasoning) {

    BigDecimal forField(int field) {
      return switch (field) {
        case 0 -> input == null ? factor : input;
        case 1 -> output == null ? factor : output;
        case 2 -> cacheRead == null ? factor : cacheRead;
        case 3 -> cacheWrite == null ? factor : cacheWrite;
        case 4 -> reasoning == null ? factor : reasoning;
        default -> throw new IllegalArgumentException("unknown price field");
      };
    }

    private static final Factor ONE = new Factor(BigDecimal.ONE, null, null, null, null, null);

    boolean isIdentity() {
      return equivalent(ONE);
    }

    Factor multiply(Factor right) {
      BigDecimal common = factor().multiply(right.factor());
      return new Factor(
          common,
          overrideFactor(forField(0).multiply(right.forField(0)), common),
          overrideFactor(forField(1).multiply(right.forField(1)), common),
          overrideFactor(forField(2).multiply(right.forField(2)), common),
          overrideFactor(forField(3).multiply(right.forField(3)), common),
          overrideFactor(forField(4).multiply(right.forField(4)), common));
    }

    private static BigDecimal overrideFactor(BigDecimal value, BigDecimal common) {
      return value.compareTo(common) == 0 ? null : value;
    }

    boolean equivalent(Factor right) {
      for (int field = 0; field < 5; field++) {
        if (forField(field).compareTo(right.forField(field)) != 0) {
          return false;
        }
      }
      return true;
    }
  }
}
