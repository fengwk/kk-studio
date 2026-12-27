package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.CatalogJson.validateKeys;
import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.CatalogPriceException.unsupportedRules;
import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingCompiler.MAX_SOURCE_RULES;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.ModelsDevConditions.Bound;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingCompiler.Factor;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingCompiler.PricePatch;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingCompiler.SourceMultiplier;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict models.dev token-price conversion to the fixed pricing rule contract. */
final class ModelsDevPricingParser {

  private static final Set<String> TEXT_KEYS = Set.of("input", "output");
  private static final Set<String> INPUT_KEYS = Set.of("price", "cache", "overrides", "unit");
  private static final Set<String> OUTPUT_KEYS = Set.of("price", "reasoning", "overrides", "unit");
  private static final Set<String> CACHE_KEYS = Set.of("read", "write", "explicit", "storage");
  private static final Set<String> TOKEN_UNITS =
      Set.of("token", "tokens", "per_million", "million_tokens");

  private ModelsDevPricingParser() {}

  /** Imports supported text prices, reporting excluded components and rules. */
  static ModelPricingDTO parse(JsonNode node, List<String> issues) {
    if (node == null || node.isNull()) {
      throw noPrice();
    }
    JsonNode cost = CatalogJson.requireObject(node, "cost");
    for (String key : cost.propertyNames()) {
      if (!"text".equals(key) && !"multipliers".equals(key) && !cost.get(key).isNull()) {
        issues.add("non-token cost is not included: " + key);
      }
    }
    JsonNode text = cost.get("text");
    if (text == null || text.isNull()) {
      throw noPrice();
    }

    ModelRateSetDTO base = new ModelRateSetDTO();

    JsonNode textNode = CatalogJson.requireObject(text, "cost.text");
    validateKeys(textNode, TEXT_KEYS, "cost.text");
    JsonNode input = textNode.get("input");
    List<PricePatch> overrides = new ArrayList<>();
    if (input == null || input.isNull()) {
      base.setInput(BigDecimal.ZERO);
      base.setCacheRead(BigDecimal.ZERO);
      base.setCacheWrite(BigDecimal.ZERO);
      base.setCacheWriteByTtl(Map.of());
    } else {
      parseInput(CatalogJson.requireObject(input, "cost.text.input"), base, overrides, issues);
    }
    JsonNode output = textNode.get("output");
    if (output == null || output.isNull()) {
      base.setOutput(BigDecimal.ZERO);
      base.setReasoning(null);
    } else {
      parseOutput(CatalogJson.requireObject(output, "cost.text.output"), base, overrides, issues);
    }
    return PricingCompiler.compile(
        base, overrides, parseMultipliers(cost.get("multipliers"), issues));
  }

  private static void parseInput(
      JsonNode input, ModelRateSetDTO base, List<PricePatch> overrides, List<String> issues) {
    validateKeys(input, INPUT_KEYS, "cost.text.input");
    validateUnit(input.get("unit"), "cost.text.input.unit");
    parsePricePatches(input.get("overrides"), overrides, true, issues);
    base.setInput(zeroIfNull(CatalogJson.decimal(input.get("price"), "cost.text.input.price")));
    JsonNode cache = input.get("cache");
    if (cache == null || cache.isNull()) {
      base.setCacheRead(BigDecimal.ZERO);
      base.setCacheWrite(BigDecimal.ZERO);
      base.setCacheWriteByTtl(Map.of());
      return;
    }
    JsonNode cacheNode = CatalogJson.requireObject(cache, "cost.text.input.cache");
    validateKeys(cacheNode, CACHE_KEYS, "cost.text.input.cache");
    if (cacheNode.has("explicit")) {
      issues.add("explicit cache pricing is not included");
    }
    if (cacheNode.has("storage")) {
      issues.add("cache storage cost is not included");
    }
    base.setCacheRead(
        zeroIfNull(CatalogJson.decimal(cacheNode.get("read"), "cost.text.input.cache.read")));
    setCacheWrite(base, cacheNode.get("write"));
  }

  private static void parseOutput(
      JsonNode output, ModelRateSetDTO base, List<PricePatch> overrides, List<String> issues) {
    validateKeys(output, OUTPUT_KEYS, "cost.text.output");
    validateUnit(output.get("unit"), "cost.text.output.unit");
    parsePricePatches(output.get("overrides"), overrides, false, issues);
    base.setOutput(zeroIfNull(CatalogJson.decimal(output.get("price"), "cost.text.output.price")));
    base.setReasoning(CatalogJson.decimal(output.get("reasoning"), "cost.text.output.reasoning"));
  }

  private static void parsePricePatches(
      JsonNode source, List<PricePatch> target, boolean input, List<String> issues) {
    if (source == null || source.isNull()) {
      return;
    }
    if (!source.isArray()) {
      throw new CatalogPriceException("text price overrides must be an array");
    }
    for (int i = 0; i < source.size(); i++) {
      JsonNode item = CatalogJson.requireObject(source.get(i), "text price override");
      Set<String> allowed =
          input ? Set.of("when", "price", "cache") : Set.of("when", "price", "reasoning");
      validateKeys(item, allowed, "text price override");
      JsonNode when = CatalogJson.requireObject(item.get("when"), "price override.when");
      Set<String> unknownKeys = new LinkedHashSet<>();
      ModelsDevConditions.validateCondition(when, unknownKeys);
      BigDecimal price = CatalogJson.decimal(item.get("price"), "text price override.price");
      BigDecimal cacheRead = null;
      BigDecimal cacheWrite = null;
      Map<String, BigDecimal> cacheWriteByTtl = null;
      boolean cacheWriteByTtlSpecified = false;
      if (input && item.has("cache")) {
        JsonNode cache = CatalogJson.requireObject(item.get("cache"), "text price override.cache");
        validateKeys(cache, CACHE_KEYS, "text price override.cache");
        if (cache.has("explicit")) {
          issues.add("explicit cache pricing is not included");
        }
        if (cache.has("storage")) {
          issues.add("cache storage cost is not included");
        }
        cacheRead = CatalogJson.decimal(cache.get("read"), "text price override.cache.read");
        JsonNode write = cache.get("write");
        if (cache.has("write")) {
          if (write == null || write.isNull()) {
            throw unsupportedRules("cache write override has no representable price");
          }
          if (write.isObject()) {
            cacheWriteByTtl = parseTtlRates(write, "text price override.cache.write", true);
          } else {
            cacheWrite = CatalogJson.decimal(write, "text price override.cache.write");
            cacheWriteByTtl = Map.of();
          }
          cacheWriteByTtlSpecified = true;
        }
      }
      boolean reasoningSpecified = !input && item.has("reasoning");
      BigDecimal reasoning =
          reasoningSpecified
              ? CatalogJson.decimal(item.get("reasoning"), "text price override.reasoning")
              : null;
      if (price == null
          && cacheRead == null
          && cacheWrite == null
          && !cacheWriteByTtlSpecified
          && !reasoningSpecified) {
        throw unsupportedRules("price override without a token fee patch");
      }
      if (!unknownKeys.isEmpty()) {
        String side = input ? "input" : "output";
        reportSkippedRule("cost.text." + side + ".overrides[" + i + "]", unknownKeys, issues);
        continue;
      }
      validateKeys(when, Set.of("context"), "price override.when");
      Bound bound = ModelsDevConditions.contextBound(when.get("context"));
      target.add(
          new PricePatch(
              bound.min(),
              bound.max(),
              input,
              price,
              cacheRead,
              cacheWrite,
              cacheWriteByTtl,
              cacheWriteByTtlSpecified,
              reasoning,
              reasoningSpecified));
      if (target.size() > MAX_SOURCE_RULES) {
        throw unsupportedRules("pricing rule budget exceeded");
      }
    }
  }

  private static Map<String, BigDecimal> parseTtlRates(
      JsonNode node, String path, boolean override) {
    Map<String, BigDecimal> rates = new LinkedHashMap<>();
    for (String key : node.propertyNames()) {
      String ttl = Long.toString(ttlSeconds(key));
      BigDecimal rate = CatalogJson.decimal(node.get(key), path + "." + key);
      if (rate == null || rates.put(ttl, rate) != null) {
        String reason = "cache write contains invalid or duplicate TTL price";
        throw override ? unsupportedRules(reason) : new CatalogPriceException(reason);
      }
    }
    return override ? Map.copyOf(rates) : rates;
  }

  private static List<SourceMultiplier> parseMultipliers(JsonNode source, List<String> issues) {
    if (source == null || source.isNull()) {
      return List.of();
    }
    if (!source.isArray()) {
      throw unsupportedRules("multipliers must be an array");
    }
    List<SourceMultiplier> result = new ArrayList<>();
    for (int i = 0; i < source.size(); i++) {
      JsonNode item = CatalogJson.requireObject(source.get(i), "cost.multipliers[]");
      validateKeys(item, Set.of("when", "factor"), "cost multiplier");
      Factor factor = factors(item.get("factor"), issues);
      JsonNode when = CatalogJson.requireObject(item.get("when"), "cost multiplier.when");
      Set<String> unknownKeys = new LinkedHashSet<>();
      boolean hasRegion = ModelsDevConditions.validateCondition(when, unknownKeys);
      if (!unknownKeys.isEmpty()) {
        reportSkippedRule("cost.multipliers[" + i + "]", unknownKeys, issues);
        continue;
      }
      if (hasRegion) {
        issues.add("ignored region multiplier");
        continue;
      }
      if (factor == null || factor.isIdentity()) {
        continue;
      }
      for (PricingBranch branch : ModelsDevConditions.normalize(when)) {
        if (branch.tiers() != null && branch.time() != null) {
          throw unsupportedRules("combined service-tier and UTC-time multiplier condition");
        }
        result.add(
            new SourceMultiplier(
                branch.date(),
                branch.tiers() == null ? List.of() : branch.tiers(),
                branch.time(),
                factor));
        if (result.size() > MAX_SOURCE_RULES) {
          throw unsupportedRules("pricing rule budget exceeded");
        }
      }
    }
    return List.copyOf(result);
  }

  private static Factor factors(JsonNode node, List<String> issues) {
    if (node == null || node.isNull()) {
      throw unsupportedRules("multiplier has no factor");
    }
    if (node.isNumber()) {
      BigDecimal value = CatalogJson.decimal(node, "cost multiplier.factor");
      return new Factor(value, null, null, null, null, null);
    }
    JsonNode factor = CatalogJson.requireObject(node, "cost multiplier.factor");
    for (String key : factor.propertyNames()) {
      if (!"text".equals(key) && !factor.get(key).isNull()) {
        issues.add("non-token multiplier is not included: " + key);
      }
    }
    JsonNode text = factor.get("text");
    if (text == null || text.isNull()) {
      return null;
    }
    if (text.isNumber()) {
      return new Factor(CatalogJson.decimal(text, "factor.text"), null, null, null, null, null);
    }
    JsonNode textFactors = CatalogJson.requireObject(text, "factor.text");
    validateKeys(textFactors, Set.of("input", "output"), "factor.text");
    BigDecimal input = null;
    BigDecimal output = null;
    BigDecimal cacheRead = null;
    BigDecimal cacheWrite = null;
    BigDecimal reasoning = null;
    JsonNode inputNode = textFactors.get("input");
    if (inputNode != null && !inputNode.isNull()) {
      if (inputNode.isNumber()) {
        input = CatalogJson.decimal(inputNode, "factor.text.input");
      } else {
        JsonNode inputObject = CatalogJson.requireObject(inputNode, "factor.text.input");
        validateKeys(inputObject, Set.of("price", "cache"), "factor.text.input");
        input = CatalogJson.decimal(inputObject.get("price"), "factor.text.input.price");
        JsonNode cache = inputObject.get("cache");
        if (cache != null && !cache.isNull()) {
          JsonNode cacheObject = CatalogJson.requireObject(cache, "factor.text.input.cache");
          validateKeys(cacheObject, Set.of("read", "write"), "factor.text.input.cache");
          cacheRead = CatalogJson.decimal(cacheObject.get("read"), "factor.text.input.cache.read");
          cacheWrite =
              CatalogJson.decimal(cacheObject.get("write"), "factor.text.input.cache.write");
        }
      }
    }
    JsonNode outputNode = textFactors.get("output");
    if (outputNode != null && !outputNode.isNull()) {
      if (outputNode.isNumber()) {
        output = CatalogJson.decimal(outputNode, "factor.text.output");
      } else {
        JsonNode outputObject = CatalogJson.requireObject(outputNode, "factor.text.output");
        validateKeys(outputObject, Set.of("price", "reasoning"), "factor.text.output");
        output = CatalogJson.decimal(outputObject.get("price"), "factor.text.output.price");
        reasoning =
            CatalogJson.decimal(outputObject.get("reasoning"), "factor.text.output.reasoning");
      }
    }
    return new Factor(BigDecimal.ONE, input, output, cacheRead, cacheWrite, reasoning);
  }

  private static void reportSkippedRule(String rule, Set<String> unknownKeys, List<String> issues) {
    issues.add(
        "ignored "
            + rule
            + " with unknown pricing condition(s): "
            + String.join(", ", unknownKeys)
            + "; estimated costs may differ from upstream");
  }

  private static void setCacheWrite(ModelRateSetDTO base, JsonNode write) {
    if (write == null || write.isNull()) {
      base.setCacheWrite(BigDecimal.ZERO);
      base.setCacheWriteByTtl(Map.of());
      return;
    }
    if (!write.isObject()) {
      base.setCacheWrite(zeroIfNull(CatalogJson.decimal(write, "cost.text.input.cache.write")));
      base.setCacheWriteByTtl(Map.of());
      return;
    }
    Map<String, BigDecimal> byTtl = parseTtlRates(write, "cost.text.input.cache.write", false);
    if (byTtl.isEmpty()) {
      base.setCacheWrite(BigDecimal.ZERO);
      base.setCacheWriteByTtl(Map.of());
    } else {
      base.setCacheWrite(null);
      base.setCacheWriteByTtl(byTtl);
    }
  }

  private static long ttlSeconds(String key) {
    if (key == null || key.length() < 2) {
      throw new CatalogPriceException("cache write has invalid TTL key");
    }
    char unit = key.charAt(key.length() - 1);
    long amount;
    try {
      amount = Long.parseLong(key.substring(0, key.length() - 1));
    } catch (NumberFormatException error) {
      throw new CatalogPriceException("cache write has invalid TTL key");
    }
    long multiplier =
        switch (unit) {
          case 's' -> 1;
          case 'm' -> 60;
          case 'h' -> 3600;
          case 'd' -> 86400;
          default -> throw new CatalogPriceException("cache write has invalid TTL unit");
        };
    try {
      long ttl = Math.multiplyExact(amount, multiplier);
      if (ttl <= 0) {
        throw new CatalogPriceException("cache write TTL must be positive");
      }
      return ttl;
    } catch (ArithmeticException error) {
      throw new CatalogPriceException("cache write TTL is too large");
    }
  }

  private static void validateUnit(JsonNode unit, String path) {
    if (unit != null
        && !unit.isNull()
        && (!unit.isString() || !TOKEN_UNITS.contains(unit.stringValue()))) {
      throw new CatalogPriceException("unsupported v2 price unit at " + path);
    }
  }

  private static CatalogPriceException noPrice() {
    return new CatalogPriceException("model has no token price; no price was imported");
  }

  private static BigDecimal zeroIfNull(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }
}
