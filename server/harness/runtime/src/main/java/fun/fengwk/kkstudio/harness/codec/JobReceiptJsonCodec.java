package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.*;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;

import java.util.UUID;

final class JobReceiptJsonCodec {
  private JobReceiptJsonCodec() {}

  static JsonNode encode(JobReceipt job) {
    ObjectNode n = HistoryValueCodecs.NODES.objectNode();
    n.put("jobId", job.jobId());
    n.put("kind", job.kind().name());
    n.put("status", job.status().name());
    n.put("title", job.title());
    put(n, "toolCallId", job.toolCallId());
    put(n, "childThreadId", job.childThreadId() == null ? null : job.childThreadId().toString());
    put(n, "report", job.report());
    put(n, "error", job.error());
    put(n, "cancelReason", job.cancelReason() == null ? null : job.cancelReason().name());
    return n;
  }

  private static void put(ObjectNode n, String k, String v) {
    if (v != null) {
      n.put(k, v);
    }
  }

  static JobReceipt decode(JsonNode value) {
    ObjectNode n = object(value, "job");
    requireFields(
        n,
        orderedSet("jobId", "kind", "status", "title"),
        orderedSet("toolCallId", "childThreadId", "report", "error", "cancelReason"),
        "job");
    String child = JsonCodecSupport.nullableText(n, "childThreadId", "job");
    return new JobReceipt(
        JsonCodecSupport.text(n, "jobId"),
        JobKind.valueOf(JsonCodecSupport.text(n, "kind")),
        JobStatus.valueOf(JsonCodecSupport.text(n, "status")),
        JsonCodecSupport.text(n, "title"),
        JsonCodecSupport.nullableText(n, "toolCallId", "job"),
        child == null ? null : UUID.fromString(child),
        JsonCodecSupport.nullableText(n, "report", "job"),
        JsonCodecSupport.nullableText(n, "error", "job"),
        n.get("cancelReason") == null || n.get("cancelReason").isNull()
            ? null
            : JsonCodecSupport.readEnum(
                JobCancelReason.class,
                JsonCodecSupport.text(n, "cancelReason"),
                "job.cancelReason"));
  }
}
