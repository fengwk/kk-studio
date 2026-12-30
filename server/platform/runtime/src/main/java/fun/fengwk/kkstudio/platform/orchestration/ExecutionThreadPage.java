package fun.fengwk.kkstudio.platform.orchestration;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery.Item;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery.Rows;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** CLI thread query argument and response limits, shared by platform and product handlers. */
public final class ExecutionThreadPage {
  private static final int RESPONSE_BYTES = 32 * 1024;
  private static final int ENVELOPE_BYTES = 512;

  private ExecutionThreadPage() {}

  public static Map<String, String> options(List<String> args, int offset, Set<String> allowed) {
    if ((args.size() - offset) % 2 != 0) {
      throw new IllegalArgumentException();
    }
    Map<String, String> result = new HashMap<>();
    for (int i = offset; i < args.size(); i += 2) {
      String name = args.get(i);
      if (!allowed.contains(name) || result.putIfAbsent(name, args.get(i + 1)) != null) {
        throw new IllegalArgumentException();
      }
    }
    return result;
  }

  public static Long id(String value) {
    return DecimalLongs.parsePositive(value, "id");
  }

  public static int limit(Map<String, String> options) {
    String raw = options.getOrDefault("--limit", "20");
    if (!raw.matches("[1-9][0-9]{0,2}")) {
      throw new IllegalArgumentException();
    }
    int limit = Integer.parseInt(raw);
    if (limit > 100) {
      throw new IllegalArgumentException();
    }
    return limit;
  }

  // Around must retain its anchor and both sides. Cap each text before reading the window,
  // budgeting for worst-case JSON escaping (six bytes per character) and fixed item fields.
  static int historyChars(boolean detail, boolean around, int limit) {
    int cap = detail ? 2048 : 160;
    if (around) {
      cap = Math.min(cap, ((RESPONSE_BYTES - ENVELOPE_BYTES) / limit - 222) / 6);
    }
    return cap;
  }

  public static ExecutionResult render(ObjectMapper json, Rows rows, int limit, boolean history) {
    if (rows.exhausted()) {
      return ExecutionOperations.success(json, new Page(List.of(), null, "SCAN_LIMIT"));
    }
    if (!rows.anchorValid()) {
      return ExecutionOperations.forbidden();
    }
    List<Item> items = new ArrayList<>();
    boolean bytes = false;
    int remaining = RESPONSE_BYTES - ENVELOPE_BYTES;
    for (Item item : rows.items()) {
      if (items.size() == limit) {
        break;
      }
      int cost = json.writeValueAsString(item).getBytes(StandardCharsets.UTF_8).length + 1;
      if (cost > remaining) {
        bytes = true;
        break;
      }
      remaining -= cost;
      items.add(item);
    }
    boolean more = bytes || rows.more() || rows.items().size() > limit;
    Long next = more ? items.getLast().entryId() : null;
    return ExecutionOperations.success(
        json, new Page(history ? items.reversed() : items, next, bytes ? "BYTE_LIMIT" : null));
  }

  private record Page(
      List<Item> items,
      @JsonFormat(shape = JsonFormat.Shape.STRING) @Nullable Long nextFrom,
      @Nullable String omitted) {}
}
