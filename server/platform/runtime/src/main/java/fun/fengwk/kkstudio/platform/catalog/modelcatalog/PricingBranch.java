package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.CatalogPriceException.unsupportedRules;
import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.PricingCompiler.MAX_SOURCE_RULES;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** One conjunction of half-open date, tier and UTC constraints. Null means unrestricted. */
record PricingBranch(DateRange date, List<String> tiers, TimeWindow time) {
  record TimeWindow(String start, String end, List<Integer> weekdays) {}

  record DateRange(LocalDate from, LocalDate until) {}

  static List<PricingBranch> combineBranches(List<List<PricingBranch>> parts, boolean conjunction) {
    if (!conjunction) {
      List<PricingBranch> union = new ArrayList<>();
      for (List<PricingBranch> part : parts) {
        union.addAll(part);
        if (union.size() > MAX_SOURCE_RULES) {
          throw unsupportedRules("pricing condition branch budget exceeded");
        }
      }
      return List.copyOf(union);
    }
    List<PricingBranch> product = List.of(new PricingBranch(null, null, null));
    for (List<PricingBranch> part : parts) {
      List<PricingBranch> next = new ArrayList<>();
      for (PricingBranch left : product) {
        for (PricingBranch right : part) {
          PricingBranch merged = intersect(left, right);
          if (merged != null) {
            next.add(merged);
            if (next.size() > MAX_SOURCE_RULES) {
              throw unsupportedRules("pricing condition branch budget exceeded");
            }
          }
        }
      }
      product = List.copyOf(next);
    }
    return product;
  }

  static List<PricingBranch> dateBranches(DateRange range, boolean negated) {
    if (!negated) {
      return List.of(new PricingBranch(range, null, null));
    }
    List<PricingBranch> result = new ArrayList<>(2);
    if (range.from() != null) {
      result.add(new PricingBranch(new DateRange(null, range.from()), null, null));
    }
    if (range.until() != null) {
      result.add(new PricingBranch(new DateRange(range.until(), null), null, null));
    }
    return List.copyOf(result);
  }

  static List<PricingBranch> timeBranches(TimeWindow window, boolean negated) {
    if (!negated) {
      return List.of(new PricingBranch(null, null, window));
    }
    List<PricingBranch> result = new ArrayList<>();
    for (int weekday = 1; weekday <= 7; weekday++) {
      if (!window.weekdays().isEmpty() && !window.weekdays().contains(weekday)) {
        result.add(
            new PricingBranch(null, null, new TimeWindow("00:00", "24:00", List.of(weekday))));
        continue;
      }
      if (!"00:00".equals(window.start())) {
        result.add(
            new PricingBranch(
                null, null, new TimeWindow("00:00", window.start(), List.of(weekday))));
      }
      if (!"24:00".equals(window.end())) {
        result.add(
            new PricingBranch(null, null, new TimeWindow(window.end(), "24:00", List.of(weekday))));
      }
    }
    return List.copyOf(result);
  }

  private static PricingBranch intersect(PricingBranch left, PricingBranch right) {
    DateRange date = intersect(left.date(), right.date());
    if (left.date() != null && right.date() != null && date == null) {
      return null;
    }
    List<String> tiers = intersect(left.tiers(), right.tiers());
    if (left.tiers() != null && right.tiers() != null && tiers.isEmpty()) {
      return null;
    }
    TimeWindow time = intersect(left.time(), right.time());
    if (left.time() != null && right.time() != null && time == null) {
      return null;
    }
    return new PricingBranch(date, tiers, time);
  }

  private static DateRange intersect(DateRange left, DateRange right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    LocalDate from = later(left.from(), right.from());
    LocalDate until = earlier(left.until(), right.until());
    return from != null && until != null && !from.isBefore(until)
        ? null
        : new DateRange(from, until);
  }

  private static <T extends Comparable<? super T>> T later(T left, T right) {
    if (left == null) {
      return right;
    }
    return right == null || left.compareTo(right) > 0 ? left : right;
  }

  private static <T extends Comparable<? super T>> T earlier(T left, T right) {
    if (left == null) {
      return right;
    }
    return right == null || left.compareTo(right) < 0 ? left : right;
  }

  private static List<String> intersect(List<String> left, List<String> right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    return left.stream().filter(right::contains).toList();
  }

  private static TimeWindow intersect(TimeWindow left, TimeWindow right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    List<Integer> weekdays = intersectDays(left.weekdays(), right.weekdays());
    if (weekdays != null && weekdays.isEmpty()) {
      return null;
    }
    String start = later(left.start(), right.start());
    String end = earlier(left.end(), right.end());
    return start.compareTo(end) < 0
        ? new TimeWindow(start, end, weekdays == null ? List.of() : weekdays)
        : null;
  }

  private static List<Integer> intersectDays(List<Integer> left, List<Integer> right) {
    if (left.isEmpty()) {
      return right.isEmpty() ? null : right;
    }
    if (right.isEmpty()) {
      return left;
    }
    return left.stream().filter(right::contains).toList();
  }

  static void ensureDisjointBranches(List<PricingBranch> branches) {
    for (int left = 0; left < branches.size(); left++) {
      for (int right = left + 1; right < branches.size(); right++) {
        if (intersect(branches.get(left), branches.get(right)) != null) {
          throw unsupportedRules("compound OR branches overlap");
        }
      }
    }
  }
}
