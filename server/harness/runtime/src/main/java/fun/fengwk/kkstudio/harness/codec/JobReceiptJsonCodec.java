package fun.fengwk.kkstudio.harness.codec;

import static fun.fengwk.kkstudio.common.json.JsonCodecSupport.*;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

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
    put(n, "agent", job.agent());
    put(n, "childThreadId", job.childThreadId() == null ? null : job.childThreadId().toString());
    put(n, "report", job.report());
    put(n, "error", job.error());
    return n;
  }

  private static void put(ObjectNode n, String k, String v) {
    if (v != null) {
      n.put(k, v);
    }
  }

  static JobReceipt decode(JsonNode value) {
    if (value == null) {
      return null;
    }
    ObjectNode n = object(value, "job");
    requireFields(
        n,
        orderedSet("jobId", "kind", "status", "title"),
        orderedSet("toolCallId", "agent", "childThreadId", "report", "error"),
        "job");
    String child = HistoryValueCodecs.nullableText(n, "childThreadId");
    return new JobReceipt(
        HistoryValueCodecs.text(n, "jobId"),
        JobKind.valueOf(HistoryValueCodecs.text(n, "kind")),
        JobStatus.valueOf(HistoryValueCodecs.text(n, "status")),
        HistoryValueCodecs.text(n, "title"),
        HistoryValueCodecs.nullableText(n, "toolCallId"),
        HistoryValueCodecs.nullableText(n, "agent"),
        child == null ? null : UUID.fromString(child),
        HistoryValueCodecs.nullableText(n, "report"),
        HistoryValueCodecs.nullableText(n, "error"));
  }
}
