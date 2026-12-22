package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable bounded projection state. Closed steps are never retained. */
public record LocalStepCheckpoint(
    String streamEpoch,
    long lastSeq,
    boolean gapSeen,
    int lastClosedStep,
    List<String> pendingInputs,
    boolean receiptSinceClose,
    boolean waiting,
    LocalStepFrame.Step pendingClose,
    LocalStepFrame.Question question,
    OpenStep openStep,
    List<JobView> liveJobs,
    List<JobReceipt> pendingReceipts,
    LocalStepFrame.Session nativeSession,
    boolean ended,
    boolean lastContinues,
    boolean realigning,
    boolean allowStepJump,
    boolean uncertainInputs) {
  public LocalStepCheckpoint {
    pendingInputs = List.copyOf(pendingInputs);
    liveJobs = List.copyOf(liveJobs);
    pendingReceipts = List.copyOf(pendingReceipts);
  }

  /** One original content fragment or the first occurrence of a tool. */
  public record Part(String kind, String value) {}

  /** Persistent reverse list: append copies exactly one node, never the previous fragments. */
  public record Parts(Part head, Parts tail, int size) {
    public static Parts append(Parts previous, Part part) {
      return new Parts(part, previous, previous == null ? 1 : previous.size + 1);
    }

    public List<Part> ordered() {
      var result = new ArrayList<Part>(size);
      for (Parts p = this; p != null; p = p.tail) {
        result.add(p.head);
      }
      Collections.reverse(result);
      return List.copyOf(result);
    }

    public static Parts of(List<Part> parts) {
      Parts result = null;
      for (Part part : parts) {
        result = append(result, part);
      }
      return result;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Parts parts && ordered().equals(parts.ordered());
    }

    @Override
    public int hashCode() {
      return ordered().hashCode();
    }
  }

  public record OpenStep(
      int number, Parts contents, Map<String, LocalStepFrame.Tool> tools, boolean gapBefore) {
    public OpenStep {
      tools = tools instanceof FrozenTools ? tools : new FrozenTools(tools);
    }
  }

  private static final class FrozenTools extends AbstractMap<String, LocalStepFrame.Tool> {
    private final Map<String, LocalStepFrame.Tool> values;

    private FrozenTools(Map<String, LocalStepFrame.Tool> source) {
      values = Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    @Override
    public Set<Entry<String, LocalStepFrame.Tool>> entrySet() {
      return values.entrySet();
    }

    @Override
    public LocalStepFrame.Tool get(Object key) {
      return values.get(key);
    }
  }

  public static LocalStepCheckpoint initial() {
    return new LocalStepCheckpoint(
        null, 0, false, 0, List.of(), false, false, null, null, null, List.of(), List.of(), null,
        false, false, false, false, false);
  }

  /** Flat wire representation avoids recursive JSON depth proportional to fragment count. */
  public String toJson() {
    var root = HarnessJson.STRICT_DECIMAL.createObjectNode();
    root.put("streamEpoch", streamEpoch);
    root.put("lastSeq", lastSeq);
    root.put("gapSeen", gapSeen);
    root.put("lastClosedStep", lastClosedStep);
    root.put("ended", ended);
    root.put("lastContinues", lastContinues);
    root.put("realigning", realigning);
    root.put("allowStepJump", allowStepJump);
    root.put("uncertainInputs", uncertainInputs);
    root.set("pendingInputs", HarnessJson.STRICT_DECIMAL.valueToTree(pendingInputs));
    root.put("receiptSinceClose", receiptSinceClose);
    root.put("waiting", waiting);
    root.set("pendingClose", HarnessJson.STRICT_DECIMAL.valueToTree(pendingClose));
    root.set("question", HarnessJson.STRICT_DECIMAL.valueToTree(question));
    root.set("liveJobs", HarnessJson.STRICT_DECIMAL.valueToTree(liveJobs));
    root.set("pendingReceipts", HarnessJson.STRICT_DECIMAL.valueToTree(pendingReceipts));
    root.set("nativeSession", HarnessJson.STRICT_DECIMAL.valueToTree(nativeSession));
    if (openStep != null) {
      var step = root.putObject("openStep");
      step.put("number", openStep.number);
      step.put("gapBefore", openStep.gapBefore);
      step.set(
          "contents",
          HarnessJson.STRICT_DECIMAL.valueToTree(
              openStep.contents == null ? List.of() : openStep.contents.ordered()));
      step.set("tools", HarnessJson.STRICT_DECIMAL.valueToTree(openStep.tools));
    }
    return root.toString();
  }

  public static LocalStepCheckpoint fromJson(String json) {
    var mapper = HarnessJson.STRICT_DECIMAL;
    JsonNode root = mapper.readTree(json);
    OpenStep open = null;
    if (root.has("openStep")) {
      var value = root.get("openStep");
      var tools = new LinkedHashMap<String, LocalStepFrame.Tool>();
      for (String key : value.path("tools").propertyNames()) {
        tools.put(key, mapper.treeToValue(value.path("tools").get(key), LocalStepFrame.Tool.class));
      }
      open =
          new OpenStep(
              value.path("number").asInt(),
              Parts.of(readList(value.path("contents"), Part.class)),
              tools,
              value.path("gapBefore").asBoolean());
    }
    return new LocalStepCheckpoint(
        root.path("streamEpoch").isNull() ? null : root.path("streamEpoch").asString(),
        root.path("lastSeq").asLong(),
        root.path("gapSeen").asBoolean(),
        root.path("lastClosedStep").asInt(),
        readList(root.path("pendingInputs"), String.class),
        root.path("receiptSinceClose").asBoolean(),
        root.path("waiting").asBoolean(),
        root.path("pendingClose").isNull()
            ? null
            : mapper.treeToValue(root.get("pendingClose"), LocalStepFrame.Step.class),
        root.path("question").isNull()
            ? null
            : mapper.treeToValue(root.get("question"), LocalStepFrame.Question.class),
        open,
        readList(root.path("liveJobs"), JobView.class),
        readList(root.path("pendingReceipts"), JobReceipt.class),
        root.path("nativeSession").isNull()
            ? null
            : mapper.treeToValue(root.path("nativeSession"), LocalStepFrame.Session.class),
        root.path("ended").asBoolean(),
        root.path("lastContinues").asBoolean(),
        root.path("realigning").asBoolean(),
        root.path("allowStepJump").asBoolean(),
        root.path("uncertainInputs").asBoolean());
  }

  private static <T> List<T> readList(JsonNode node, Class<T> type) {
    var result = new ArrayList<T>();
    for (JsonNode value : node) {
      result.add(HarnessJson.STRICT_DECIMAL.treeToValue(value, type));
    }
    return List.copyOf(result);
  }
}
