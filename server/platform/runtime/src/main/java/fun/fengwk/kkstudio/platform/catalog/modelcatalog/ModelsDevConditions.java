package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.CatalogJson.validateKeys;
import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.CatalogPriceException.unsupportedRules;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingBranch.DateRange;
import fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingBranch.TimeWindow;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads models.dev predicates. Validate all known syntax even in rules skipped for unknown keys.
 */
final class ModelsDevConditions {
  private ModelsDevConditions() {}

  static List<PricingBranch> normalize(JsonNode when) {
    List<PricingBranch> branches = conditionBranches(when, false);
    PricingBranch.ensureDisjointBranches(branches);
    return branches;
  }

  /** Converts supported boolean conditions to disjoint DNF branches before price compilation. */
  private static List<PricingBranch> conditionBranches(JsonNode node, boolean negated) {
    JsonNode condition = CatalogJson.requireObject(node, "cost multiplier.when");
    if (condition.size() == 1 && condition.has("not")) {
      return conditionBranches(condition.get("not"), !negated);
    }

    List<List<PricingBranch>> parts = new ArrayList<>();
    boolean timeAdded = false;
    for (String key : condition.propertyNames()) {
      JsonNode value = condition.get(key);
      switch (key) {
        case "all", "any" -> {
          if (!value.isArray()) {
            throw unsupportedRules("compound pricing condition must be an array");
          }
          boolean conjunction = key.equals("all") != negated;
          List<List<PricingBranch>> children = new ArrayList<>();
          for (JsonNode child : value) {
            children.add(conditionBranches(child, negated));
          }
          parts.add(PricingBranch.combineBranches(children, conjunction));
        }
        case "not" -> parts.add(conditionBranches(value, !negated));
        case "date" -> parts.add(PricingBranch.dateBranches(dateRange(value), negated));
        case "service_tier" -> {
          if (negated) {
            throw unsupportedRules("negated service-tier condition has no finite representation");
          }
          parts.add(List.of(new PricingBranch(null, serviceTiers(value), null)));
        }
        case "utc_hours", "utc_days" -> {
          if (!timeAdded) {
            TimeWindow window = timeWindow(condition.get("utc_hours"), condition.get("utc_days"));
            parts.add(PricingBranch.timeBranches(window, negated));
            timeAdded = true;
          }
        }
        default -> throw new CatalogPriceException("unsupported pricing condition: " + key);
      }
    }
    if (parts.isEmpty()) {
      if (negated) {
        return List.of();
      }
      return List.of(new PricingBranch(null, null, null));
    }
    return PricingBranch.combineBranches(parts, !negated);
  }

  private static List<String> serviceTiers(JsonNode node) {
    JsonNode serviceTier = CatalogJson.requireObject(node, "condition.service_tier");
    validateKeys(serviceTier, Set.of("equals", "in"), "condition.service_tier");
    if (serviceTier.has("equals") && serviceTier.has("in")) {
      throw unsupportedRules("service-tier condition cannot mix equals and in");
    }
    JsonNode values = serviceTier.get("in");
    if (values == null) {
      values = serviceTier.get("equals");
    }
    return stringValues(values, "condition.service_tier");
  }

  private static List<String> stringValues(JsonNode values, String path) {
    List<String> result = new ArrayList<>();
    if (values != null && values.isString()) {
      result.add(requiredText(values, path));
    } else if (values != null && values.isArray()) {
      for (JsonNode value : values) {
        String text = requiredText(value, path + ".in value");
        if (result.contains(text)) {
          throw unsupportedRules("duplicate service tier value");
        }
        result.add(text);
      }
    } else {
      throw unsupportedRules(path + " requires equals or an in array");
    }
    if (result.isEmpty()) {
      throw unsupportedRules(path + " must not be empty");
    }
    return List.copyOf(result);
  }

  private static DateRange dateRange(JsonNode node) {
    JsonNode date = CatalogJson.requireObject(node, "condition.date");
    validateKeys(date, Set.of("gte", "lt"), "condition.date");
    LocalDate from = localDate(date.get("gte"), "condition.date.gte");
    LocalDate until = localDate(date.get("lt"), "condition.date.lt");
    if (from == null && until == null) {
      throw unsupportedRules("date condition requires gte or lt");
    }
    if (from != null && until != null && !from.isBefore(until)) {
      throw unsupportedRules("date condition gte must be before lt");
    }
    return new DateRange(from, until);
  }

  private static LocalDate localDate(JsonNode node, String path) {
    if (node == null || node.isNull()) {
      return null;
    }
    String value = requiredText(node, path);
    if (!value.matches("\\d{4}-\\d{2}-\\d{2}")) {
      throw unsupportedRules(path + " must be YYYY-MM-DD");
    }
    try {
      return LocalDate.parse(value);
    } catch (RuntimeException error) {
      throw unsupportedRules(path + " must be a valid date");
    }
  }

  private static TimeWindow timeWindow(JsonNode hours, JsonNode days) {
    if ((hours != null && hours.isNull()) || (days != null && days.isNull())) {
      throw unsupportedRules("UTC time condition must not be null");
    }
    String start = "00:00";
    String end = "24:00";
    if (hours != null) {
      JsonNode range = CatalogJson.requireObject(hours, "condition.utc_hours");
      validateKeys(range, Set.of("gte", "lt"), "condition.utc_hours");
      if (range.isEmpty()) {
        throw unsupportedRules("empty UTC hour condition");
      }
      start = timeText(range.get("gte"), "00:00", false);
      end = timeText(range.get("lt"), "24:00", true);
    }
    if (start.compareTo(end) >= 0) {
      throw unsupportedRules("UTC time condition crosses midnight or is empty");
    }
    List<Integer> weekdays = List.of();
    if (days != null) {
      JsonNode dayFilter = CatalogJson.requireObject(days, "condition.utc_days");
      validateKeys(dayFilter, Set.of("in", "equals"), "condition.utc_days");
      if (dayFilter.has("equals") && dayFilter.has("in")) {
        throw unsupportedRules("UTC weekday condition cannot mix equals and in");
      }
      JsonNode values = dayFilter.get("in");
      if (values == null) {
        values = dayFilter.get("equals");
      }
      List<String> names = new ArrayList<>();
      if (values != null && values.isArray()) {
        for (JsonNode value : values) {
          names.add(requiredText(value, "condition.utc_days value"));
        }
      } else if (values != null && values.isString()) {
        names.add(values.stringValue());
      } else {
        throw unsupportedRules("UTC weekday condition must be equals or an array");
      }
      List<Integer> parsed = new ArrayList<>();
      for (String name : names) {
        int day =
            switch (name.toLowerCase(Locale.ROOT)) {
              case "mon", "monday" -> 1;
              case "tue", "tuesday" -> 2;
              case "wed", "wednesday" -> 3;
              case "thu", "thursday" -> 4;
              case "fri", "friday" -> 5;
              case "sat", "saturday" -> 6;
              case "sun", "sunday" -> 7;
              default -> throw unsupportedRules("unknown UTC weekday");
            };
        if (parsed.contains(day)) {
          throw unsupportedRules("duplicate UTC weekday");
        }
        parsed.add(day);
      }
      weekdays = List.copyOf(parsed);
    }
    return new TimeWindow(start, end, weekdays);
  }

  private static String timeText(JsonNode node, String fallback, boolean end) {
    if (node == null || node.isNull()) {
      return fallback;
    }
    if (!node.isString()) {
      throw unsupportedRules("UTC time boundary must be HH:mm");
    }
    String value = node.stringValue();
    if (end && "24:00".equals(value)) {
      return value;
    }
    if (!value.matches("(?:[01]\\d|2[0-3]):[0-5]\\d")) {
      throw unsupportedRules("UTC time boundary must be HH:mm");
    }
    return value;
  }

  /** Checks known syntax throughout the rule before deciding whether to compile it. */
  static boolean validateCondition(JsonNode node, Set<String> unknownKeys) {
    JsonNode when = CatalogJson.requireObject(node, "pricing condition");
    boolean hasRegion = when.has("region");
    for (String key : when.propertyNames()) {
      JsonNode value = when.get(key);
      switch (key) {
        case "region" -> {
          JsonNode region = CatalogJson.requireObject(value, "condition.region");
          validateKeys(region, Set.of("equals", "in"), "condition.region");
          JsonNode values = region.get("in");
          if (values == null) {
            values = region.get("equals");
          }
          stringValues(values, "condition.region");
        }
        case "all", "any" -> {
          if (!value.isArray()) {
            throw unsupportedRules("compound pricing condition must be an array");
          }
          for (JsonNode child : value) {
            hasRegion |= validateCondition(child, unknownKeys);
          }
        }
        case "not" -> hasRegion |= validateCondition(value, unknownKeys);
        case "service_tier" -> serviceTiers(value);
        case "context" -> contextBound(value);
        case "date" -> dateRange(value);
        case "utc_hours", "utc_days" -> timeWindow(when.get("utc_hours"), when.get("utc_days"));
        default -> unknownKeys.add(key);
      }
    }
    return hasRegion;
  }

  static Bound contextBound(JsonNode node) {
    JsonNode context = CatalogJson.requireObject(node, "condition.context");
    validateKeys(context, Set.of("gt", "gte", "lt", "lte"), "condition.context");
    Integer gt = CatalogJson.nonNegativeInt(context.get("gt"), "condition.context.gt");
    Integer gte = CatalogJson.nonNegativeInt(context.get("gte"), "condition.context.gte");
    Integer lt = CatalogJson.nonNegativeInt(context.get("lt"), "condition.context.lt");
    Integer lte = CatalogJson.nonNegativeInt(context.get("lte"), "condition.context.lte");
    if (context.isEmpty()) {
      throw unsupportedRules("context override has no input-token boundary");
    }
    int min = Math.max(gt == null ? 0 : increment(gt), gte == null ? 0 : gte);
    Integer max = minValue(lt, lte == null ? null : increment(lte));
    if (max != null && max <= min) {
      throw unsupportedRules("empty or contradictory input context range");
    }
    return new Bound(min, max);
  }

  private static int increment(int value) {
    if (value == Integer.MAX_VALUE) {
      throw unsupportedRules("input context boundary is too large");
    }
    return value + 1;
  }

  private static Integer minValue(Integer left, Integer right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    return Math.min(left, right);
  }

  record Bound(int min, Integer max) {}

  private static String requiredText(JsonNode node, String name) {
    if (node == null || !node.isString() || node.stringValue().isBlank()) {
      throw new CatalogPriceException(name + " must be a non-empty string");
    }
    return node.stringValue();
  }
}
