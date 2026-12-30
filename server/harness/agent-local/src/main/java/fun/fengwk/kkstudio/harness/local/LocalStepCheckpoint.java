package fun.fengwk.kkstudio.harness.local;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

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

/**
 * Immutable bounded projection state. Closed steps are never retained.
 *
 * <p>{@code streamEpoch} and {@code lastSeq} are the last projected frame coordinates used for
 * duplicate and gap detection; the row's {@code stream_epoch} and {@code event_cursor} columns
 * track the acknowledged event stream and also advance for non-frame events such as EXIT, so the
 * two lifecycles are deliberately distinct. {@code nativeSession} stores the handshake frame's
 * model, effort and capabilities but not its session ID; the ID is stored once in {@code
 * local_execution.native_session_id} and assembled on load. The journal's {@code
 * sessionCapabilities} is the effective capability record that may later be downgraded by a
 * rejected steer. {@code ended} is derived from {@code local_execution.terminal_status} when
 * loading and is not stored in the journal; {@code waiting} lives only in the checkpoint and drives
 * waiting-thread detection. {@code question} is the projection-active question, cleared by the next
 * step content or finish; the journal's top-level {@code question} is the interaction record
 * cleared by the answer, observation, or stop lifecycle. {@code pendingInputs} tracks native input
 * acknowledgements until the next step opens, while {@code steerInput}/{@code pendingSteer}/{@code
 * steerReceipts} track control delivery; {@code liveJobs} is the live job snapshot, while {@code
 * jobStops} records their requested stop control states.
 */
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

  /** A content fragment (possibly compacted for storage) or the first occurrence of a tool. */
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

  LocalStepCheckpoint withOpenContents(Parts contents) {
    return new LocalStepCheckpoint(
        streamEpoch,
        lastSeq,
        gapSeen,
        lastClosedStep,
        pendingInputs,
        receiptSinceClose,
        waiting,
        pendingClose,
        question,
        new OpenStep(openStep.number(), contents, openStep.tools(), openStep.gapBefore()),
        liveJobs,
        pendingReceipts,
        nativeSession,
        ended,
        lastContinues,
        realigning,
        allowStepJump,
        uncertainInputs);
  }

  /** Flat wire representation avoids recursive JSON depth proportional to fragment count. */
  public ObjectNode toJson() {
    var root = HarnessJson.STRICT_DECIMAL.createObjectNode();
    root.put("streamEpoch", streamEpoch);
    root.put("lastSeq", lastSeq);
    root.put("gapSeen", gapSeen);
    root.put("lastClosedStep", lastClosedStep);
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
    JsonNode session = HarnessJson.STRICT_DECIMAL.valueToTree(nativeSession);
    if (session.isObject()) {
      ((ObjectNode) session).remove("nativeSessionId");
    }
    root.set("nativeSession", session);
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
    return root;
  }

  public static LocalStepCheckpoint fromJournal(
      JsonNode journal, boolean ended, String nativeSessionId) {
    if (!journal.has("checkpoint")) {
      return initial();
    }
    JsonNode checkpoint = journal.get("checkpoint");
    if (!checkpoint.isObject()) {
      throw new IllegalArgumentException("Local turn checkpoint must be an object");
    }
    return fromJson(checkpoint, ended, nativeSessionId);
  }

  public void writeTo(ObjectNode journal) {
    journal.set("checkpoint", toJson());
  }

  public static LocalStepCheckpoint fromJson(JsonNode root, boolean ended, String nativeSessionId) {
    if (root == null || !root.isObject()) {
      throw new IllegalArgumentException("Local turn checkpoint must be an object");
    }
    var mapper = HarnessJson.STRICT_DECIMAL;
    OpenStep open = null;
    if (root.has("openStep")) {
      JsonNode value = root.get("openStep");
      if (!value.isObject()) {
        throw new IllegalArgumentException("Local checkpoint openStep must be an object");
      }
      var tools = new LinkedHashMap<String, LocalStepFrame.Tool>();
      for (String key : value.path("tools").propertyNames()) {
        tools.put(key, mapper.treeToValue(value.path("tools").get(key), LocalStepFrame.Tool.class));
      }
      open =
          new OpenStep(
              requiredInt(value, "number"),
              Parts.of(readList(requiredArray(value, "contents"), Part.class)),
              tools,
              requiredBoolean(value, "gapBefore"));
    }
    JsonNode streamEpochNode = required(root, "streamEpoch");
    String streamEpoch;
    if (streamEpochNode.isNull()) {
      streamEpoch = null;
    } else if (streamEpochNode.isString()) {
      streamEpoch = streamEpochNode.asString();
    } else {
      throw new IllegalArgumentException("Local checkpoint streamEpoch must be a string or null");
    }
    return new LocalStepCheckpoint(
        streamEpoch,
        requiredLong(root, "lastSeq"),
        requiredBoolean(root, "gapSeen"),
        requiredInt(root, "lastClosedStep"),
        readList(requiredArray(root, "pendingInputs"), String.class),
        requiredBoolean(root, "receiptSinceClose"),
        requiredBoolean(root, "waiting"),
        nullableValue(required(root, "pendingClose"), LocalStepFrame.Step.class),
        nullableValue(required(root, "question"), LocalStepFrame.Question.class),
        open,
        readList(requiredArray(root, "liveJobs"), JobView.class),
        readList(requiredArray(root, "pendingReceipts"), JobReceipt.class),
        session(required(root, "nativeSession"), nativeSessionId),
        ended,
        requiredBoolean(root, "lastContinues"),
        requiredBoolean(root, "realigning"),
        requiredBoolean(root, "allowStepJump"),
        requiredBoolean(root, "uncertainInputs"));
  }

  private static JsonNode required(JsonNode root, String field) {
    if (!root.has(field)) {
      throw new IllegalArgumentException("Missing Local checkpoint field: " + field);
    }
    return root.get(field);
  }

  private static JsonNode requiredArray(JsonNode root, String field) {
    JsonNode value = required(root, field);
    if (!value.isArray()) {
      throw new IllegalArgumentException("Local checkpoint field must be an array: " + field);
    }
    return value;
  }

  private static boolean requiredBoolean(JsonNode root, String field) {
    JsonNode value = required(root, field);
    if (!value.isBoolean()) {
      throw new IllegalArgumentException("Local checkpoint field must be a boolean: " + field);
    }
    return value.asBoolean();
  }

  private static long requiredLong(JsonNode root, String field) {
    JsonNode value = required(root, field);
    if (!value.isIntegralNumber() || !value.canConvertToLong()) {
      throw new IllegalArgumentException("Local checkpoint field must be an integer: " + field);
    }
    return value.asLong();
  }

  private static int requiredInt(JsonNode root, String field) {
    JsonNode value = required(root, field);
    if (!value.isIntegralNumber() || !value.canConvertToInt()) {
      throw new IllegalArgumentException("Local checkpoint field must be an integer: " + field);
    }
    return value.asInt();
  }

  private static LocalStepFrame.Session session(JsonNode node, String nativeSessionId) {
    if (node.isNull()) {
      return null;
    }
    if (!node.isObject()) {
      throw new IllegalArgumentException(
          "Local checkpoint nativeSession must be an object or null");
    }
    if (nativeSessionId == null || nativeSessionId.isBlank()) {
      throw new IllegalArgumentException("Local checkpoint session requires native_session_id");
    }
    ObjectNode copy = ((ObjectNode) node).deepCopy();
    copy.put("nativeSessionId", nativeSessionId);
    return HarnessJson.STRICT_DECIMAL.treeToValue(copy, LocalStepFrame.Session.class);
  }

  private static <T> T nullableValue(JsonNode node, Class<T> type) {
    return node.isNull() ? null : HarnessJson.STRICT_DECIMAL.treeToValue(node, type);
  }

  private static <T> List<T> readList(JsonNode node, Class<T> type) {
    var result = new ArrayList<T>();
    for (JsonNode value : node) {
      result.add(HarnessJson.STRICT_DECIMAL.treeToValue(value, type));
    }
    return List.copyOf(result);
  }
}
