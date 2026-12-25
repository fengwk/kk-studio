package fun.fengwk.kkstudio.platform.harness.local;

import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Random native frame sequences whose fields take boundary values. Step numbers and required fields
 * are mostly correct so that projection goes deep; every field can also exceed its limit.
 */
final class LocalFrameSamples {
  private static final String LONG_NAME = "t".repeat(256);
  private static final String[] TEXTS = {
    "", " ", "answer", "a\u0000b", "\ud83d", "\ud83d\ude42", "x".repeat(16 << 10)
  };
  private static final String[] TOOLS = {
    "Bash", "cat a\nb", "t\u0000", LONG_NAME, LONG_NAME + "t", " Bash", ""
  };
  private static final String[] TOOL_INPUTS = {
    "{\"command\":\"ls\"}",
    "[1]",
    "not json",
    "{\"a\":1,\"a\":2}",
    "{\"a\":1e2147483648}",
    "{\"a\":1e99999999999999999}",
    "{\"a\":1e-1000000}",
    "[".repeat(3000),
    "x".repeat(32 << 10)
  };
  private static final String[] RESULTS = {"ok", "failed", "cancelled", "unknown", "done"};
  private static final String[] AMOUNTS = {
    "0", "0.0", "1e999", "1e-999", "9".repeat(32) + "." + "9".repeat(32), "1e2147483648", "-1", ""
  };
  private static final String[] LABELS = {"", " ", "m", "m".repeat(5000)};
  private static final String[] TRIGGERS = {"auto", "a".repeat(64), "a".repeat(65), " auto", ""};
  private static final String[] JOB_STATUSES = {
    "RUNNING", "STOPPING", "COMPLETED", "FAILED", "TIMED_OUT", "CANCELLED", "UNKNOWN", "LOST"
  };
  private static final String[] TITLES = {
    "build", "\n build", "\ud83d\ude42".repeat(200), "a".repeat(201), " "
  };
  private static final String[] TIMES = {
    "2026-01-01T00:00:00Z",
    "+1000000000-12-31T23:59:59.999999999Z",
    "-1000000000-01-01T00:00:00Z",
    "yesterday"
  };
  private static final String[] CODES = {"", " ", "x", "e-1", "1", "\u00e9", "c".repeat(70)};
  private static final long[] COUNTS = {0, 1, Long.MAX_VALUE, -1};

  private final Random random;
  private final List<String> frames = new ArrayList<>();
  private int step = 1;

  private LocalFrameSamples(Random random) {
    this.random = random;
  }

  /** Frame bodies without the envelope, ending with exactly one terminal frame. */
  static List<String> sequence(Random random) {
    var samples = new LocalFrameSamples(random);
    int rounds = 1 + random.nextInt(6);
    for (int round = 0; round < rounds; round++) {
      samples.betweenSteps();
      samples.step(random.nextInt(4) > 0);
    }
    samples.ended();
    return samples.frames;
  }

  private void betweenSteps() {
    if (step == 1 || random.nextInt(4) == 0) {
      return;
    }
    switch (random.nextInt(5)) {
      case 0 -> {
        var compaction = frame("compaction");
        compaction.put("trigger", mostly("auto", TRIGGERS));
        count(compaction, "preTokens");
        count(compaction, "postTokens");
        count(compaction, "durationMs");
        add(compaction);
      }
      case 1 -> add(frame("input").put("requestId", random.nextInt(4) > 0 ? "steer:1" : "steer:9"));
      case 2 -> job();
      case 3 -> add(frame("waiting").put("jobs", random.nextInt(3)));
      default -> add(frame("resumed"));
    }
  }

  private void step(boolean closed) {
    int contents = 1 + random.nextInt(4);
    for (int i = 0; i < contents; i++) {
      switch (random.nextInt(6)) {
        case 0, 1 -> add(frame("text").put("step", step).put("text", pick(TEXTS)));
        case 2 -> add(frame("thinking").put("step", step).put("text", pick(TEXTS)));
        case 3, 4 -> tool();
        default -> job();
      }
    }
    if (!closed) {
      return;
    }
    var end = frame("step").put("step", step).put("continues", random.nextBoolean());
    if (random.nextBoolean()) {
      end.put("model", pick(LABELS)).put("effort", pick(LABELS));
    }
    if (random.nextBoolean()) {
      var usage = end.putObject("usage");
      long output = valid(COUNTS);
      usage.put("input", mostlyValid()).put("output", output);
      usage.put("cacheRead", valid(COUNTS)).put("cacheWrite", valid(COUNTS));
      if (random.nextBoolean()) {
        usage.put("reasoning", random.nextInt(4) > 0 ? output : 2);
      }
    }
    if (random.nextBoolean()) {
      count(end.putObject("context").put("tokens", valid(COUNTS)), "window");
    }
    if (random.nextBoolean()) {
      end.putObject("cost").put("amount", mostly("0.01", AMOUNTS)).put("currency", "USD");
    }
    count(end, "decodeMillis");
    add(end);
    step++;
  }

  private void tool() {
    boolean ended = random.nextBoolean();
    var tool = frame("tool").put("step", step).put("callId", "c" + random.nextInt(2));
    tool.put("state", ended ? "ended" : "started").put("tool", mostly("Bash", TOOLS));
    tool.putObject("action").put("kind", "run_command").put("command", pick(TEXTS));
    if (random.nextBoolean()) {
      tool.put("input", pick(TOOL_INPUTS)).put("inputTruncated", random.nextBoolean());
    }
    if (ended) {
      tool.put("result", mostly("ok", RESULTS)).put("exitCode", random.nextInt());
      var output = tool.putObject("output").put("text", pick(TEXTS));
      output.put("images", 0).put("other", Integer.MAX_VALUE);
      output.put("truncated", random.nextBoolean()).put("bytes", valid(COUNTS));
      var changes = tool.putArray("fileChanges");
      int size = random.nextInt(8) > 0 ? random.nextInt(33) : 33;
      for (int i = 0; i < size; i++) {
        changes.addObject().put("path", pick(TEXTS)).put("status", "modified");
      }
    }
    add(tool);
  }

  private void job() {
    var frame = frame("job");
    var job = frame.putObject("job").put("jobId", "j" + random.nextInt(2));
    job.put("kind", "SHELL").put("status", mostly("COMPLETED", JOB_STATUSES));
    job.put("title", mostly("build", TITLES)).put("activity", mostly("", TITLES));
    job.put("turns", 0).put("toolCalls", Integer.MAX_VALUE).put("stoppable", true);
    job.put("report", pick(TEXTS)).put("error", pick(TEXTS));
    job.put("startedAt", mostly(TIMES[0], TIMES));
    add(frame);
  }

  private void ended() {
    var frame = frame("ended");
    var outcome = frame.putObject("outcome");
    outcome.put("kind", pick(new String[] {"completed", "aborted", "failed", "handled"}));
    if (random.nextBoolean()) {
      outcome.put("code", pick(CODES));
    }
    if (random.nextBoolean()) {
      outcome.put("message", pick(TEXTS));
    }
    add(frame);
  }

  private void count(ObjectNode node, String field) {
    if (random.nextBoolean()) {
      node.put(field, mostlyValid());
    }
  }

  private long mostlyValid() {
    return random.nextInt(12) > 0 ? valid(COUNTS) : -1;
  }

  private long valid(long[] values) {
    return values[random.nextInt(values.length - 1)];
  }

  private String mostly(String usual, String[] values) {
    return random.nextInt(4) > 0 ? usual : pick(values);
  }

  private String pick(String[] values) {
    return values[random.nextInt(values.length)];
  }

  private static ObjectNode frame(String type) {
    return HarnessJson.STRICT_DECIMAL.createObjectNode().put("type", type);
  }

  private void add(ObjectNode frame) {
    String json = frame.toString();
    frames.add(json.substring(1, json.length() - 1));
  }
}
