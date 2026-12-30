package fun.fengwk.kkstudio.platform.harness.local;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.realtime.RealtimeEvent;
import fun.fengwk.kkstudio.harness.local.LocalCheckpointBatch;
import fun.fengwk.kkstudio.harness.local.LocalStepAction;
import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint;
import fun.fengwk.kkstudio.harness.local.LocalStepFrame;
import fun.fengwk.kkstudio.harness.local.LocalStepProjector;
import fun.fengwk.kkstudio.harness.local.LocalStepProtocol;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Applies Local runtime events to the turn projection and publishes output deltas. */
final class LocalTurnEventWriter {
  private static final Logger log = LoggerFactory.getLogger(LocalTurnEventWriter.class);

  private final RealtimeEventSink realtime;

  LocalTurnEventWriter(RealtimeEventSink realtime) {
    this.realtime = realtime;
  }

  void apply(LocalTurnWork work, List<Event> events) {
    var actions = new ArrayList<LocalStepAction>();
    var checkpoint = work.checkpoint();
    var projector = work.projector();
    var storageBatch = new LocalCheckpointBatch();
    var deltas = new ArrayList<ProviderStreamEvent>();
    boolean exited = false;
    boolean changed = false;
    boolean adjacentDelta = false;
    String nativeId = null;
    Event last = null;
    long cursor = work.turn.cursor();
    for (Event event : List.copyOf(events)) {
      if (!work.turn.id().equals(event.runId())
          || event.cursor() != ++cursor
          || work.turn.epoch() != null && !work.turn.epoch().equals(event.epoch())) {
        throw new IllegalArgumentException("Unexpected local run event coordinate");
      }
      last = event;
      if (!work.stopped() && !checkpoint.ended()) {
        LocalStepProjector.Projection projection = null;
        LocalStepFrame frame = null;
        if (event.kind() == EventKind.EXIT && event.exited()) {
          projection =
              projector.terminate(
                  projector.includePendingInputs(checkpoint, pendingInputs(work, actions)),
                  new LocalStepFrame.Outcome(
                      "failed",
                      "RUNTIME_EXITED",
                      "The native process exited without an ended frame."));
        } else if (event.kind() == EventKind.RECORD || event.kind() == EventKind.TERMINAL) {
          try {
            frame = LocalStepProtocol.decode(event.json());
            if (frame instanceof LocalStepFrame.Input input
                && !awaitsReply(work, checkpoint, actions, input.requestId())) {
              throw new LocalStepProtocol.ProtocolException("Unexpected input acknowledgement");
            }
            var projected = checkpoint;
            if (frame instanceof LocalStepFrame.Ended) {
              projected = projector.includePendingInputs(checkpoint, pendingInputs(work, actions));
            }
            projection = projector.apply(projected, frame);
          } catch (RuntimeException invalid) {
            log.error("Failed to apply Local runtime frame {}", frameType(event.json()), invalid);
            projection =
                projector.terminate(
                    projector.includePendingInputs(checkpoint, pendingInputs(work, actions)),
                    new LocalStepFrame.Outcome(
                        "failed", "LOCAL_PROTOCOL_ERROR", "Invalid local runtime protocol."));
            work.data.put("abortNative", true);
            frame = null;
          }
          if (frame != null) {
            if (frame instanceof LocalStepFrame.Session session) {
              nativeId = session.nativeSessionId();
              work.data.set(
                  "sessionCapabilities",
                  HarnessJson.STRICT_DECIMAL.valueToTree(session.capabilities()));
            } else if (frame instanceof LocalStepFrame.Question question) {
              work.answers().closeQuestion();
              work.data.set("question", questionFrame(question));
              work.data.put("questionInteractionId", Long.toString(work.tx.nextId()));
              work.data.put("questionCreatedAt", work.tx.now().toEpochMilli());
            } else if (frame instanceof LocalStepFrame.Approval approval) {
              work.approvals().open(approval, work.tx.nextId(), work.tx.now(), work.yolo());
            } else if (frame instanceof LocalStepFrame.ApprovalClosed closed) {
              work.approvals().close(closed.requestId());
            } else if (frame instanceof LocalStepFrame.Subagent subagent) {
              work.local.saveSubagent(work.turn, subagent);
            } else if (frame instanceof LocalStepFrame.SubagentItem item) {
              work.local.saveSubagentItem(work.turn.id(), item);
            } else if (frame instanceof LocalStepFrame.SubagentDropped dropped) {
              work.local.markSubagentIncomplete(work.turn.id(), dropped.subagentId());
            }
            if (frame instanceof LocalStepFrame.Text text) {
              appendDelta(deltas, new ProviderStreamEvent.TextDelta(text.text()), adjacentDelta);
            } else if (frame instanceof LocalStepFrame.Thinking thinking) {
              appendDelta(
                  deltas, new ProviderStreamEvent.ThinkingDelta(thinking.text()), adjacentDelta);
            }
            adjacentDelta =
                frame instanceof LocalStepFrame.Text || frame instanceof LocalStepFrame.Thinking;
            changed |=
                !(frame instanceof LocalStepFrame.Text)
                    && !(frame instanceof LocalStepFrame.Thinking)
                    && !(frame instanceof LocalStepFrame.SubagentItem)
                    && !(frame instanceof LocalStepFrame.SubagentDropped);
          }
        }
        var next = projection == null ? checkpoint : projection.checkpoint();
        storageBatch.observe(frame, checkpoint, next);
        if (projection != null) {
          checkpoint = next;
          actions.addAll(projection.actions());
        }
      }
      exited |= event.kind() == EventKind.EXIT && event.exited();
    }
    Long oldHead = work.thread.headEntryId();
    work.writeProjection(
        new LocalStepProjector.Projection(storageBatch.forStorage(checkpoint), actions));
    if (changed && oldHead.equals(work.thread.headEntryId())) {
      work.thread = work.thread.touchVersion(work.tx.now());
      work.tx.threads().update(work.thread);
    }
    if (last != null) {
      work.local.advanceBatch(
          work.turn.id(), last.epoch(), work.turn.cursor(), last.cursor(), nativeId);
    }
    work.turn = work.local.find(work.turn.id()).orElseThrow();
    publish(work, deltas);
    work.save();
    if (exited) {
      work.exit(ExecutionExitState.REMOTE_ACKNOWLEDGED);
    }
  }

  private static String frameType(String json) {
    try {
      var type = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, json).path("type");
      return type.isString() ? type.asString() : "unknown";
    } catch (RuntimeException invalid) {
      return "unknown";
    }
  }

  private static ObjectNode questionFrame(LocalStepFrame.Question question) {
    ObjectNode frame = HarnessJson.STRICT_DECIMAL.createObjectNode();
    frame.put("type", "question");
    frame.put("streamEpoch", question.streamEpoch());
    frame.put("seq", question.seq());
    frame.put("requestId", question.requestId());
    frame.set(
        "question", JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, question.questionJson()));
    return frame;
  }

  static Map<String, String> pendingInputs(LocalTurnWork work, List<LocalStepAction> actions) {
    var pending = new LinkedHashMap<>(LocalStepProjector.pendingInputs(work.data, work.queued));
    pending.keySet().removeAll(openedInputs(actions));
    return pending;
  }

  /** 原生确认只能指向仍在排队、且尚未确认或写入步骤的插话；历史按它查找命令。 */
  private static boolean awaitsReply(
      LocalTurnWork work,
      LocalStepCheckpoint checkpoint,
      List<LocalStepAction> actions,
      String requestId) {
    return !checkpoint.pendingInputs().contains(requestId)
        && !openedInputs(actions).contains(requestId)
        && work.queued.stream()
            .anyMatch(command -> requestId.equals("steer:" + command.sequence()));
  }

  private static Set<String> openedInputs(List<LocalStepAction> actions) {
    var opened = new HashSet<String>();
    for (var action : actions) {
      if (action instanceof LocalStepAction.OpenStep open
          && open.opening() instanceof LocalStepAction.Opening.SteerInputs steer) {
        opened.addAll(steer.requestIds());
      }
    }
    return opened;
  }

  static void appendDelta(
      List<ProviderStreamEvent> deltas, ProviderStreamEvent delta, boolean adjacent) {
    if (adjacent && !deltas.isEmpty()) {
      var previous = deltas.getLast();
      if (previous instanceof ProviderStreamEvent.TextDelta a
          && delta instanceof ProviderStreamEvent.TextDelta b) {
        deltas.set(deltas.size() - 1, new ProviderStreamEvent.TextDelta(a.text() + b.text()));
        return;
      }
      if (previous instanceof ProviderStreamEvent.ThinkingDelta a
          && delta instanceof ProviderStreamEvent.ThinkingDelta b) {
        deltas.set(deltas.size() - 1, new ProviderStreamEvent.ThinkingDelta(a.text() + b.text()));
        return;
      }
    }
    deltas.add(delta);
  }

  private void publish(LocalTurnWork work, List<ProviderStreamEvent> deltas) {
    if (deltas.isEmpty()) {
      return;
    }
    var events = new ArrayList<RealtimeEvent>();
    long sequence = work.data.path("outputSequence").asLong(0);
    for (var delta : deltas) {
      events.add(
          new RealtimeEvent.ModelDelta(
              work.thread.id(), work.turn.id(), 1, ++sequence, delta, work.tx.now()));
    }
    events.add(
        new RealtimeEvent.ModelCheckpoint(
            work.thread.id(), work.turn.id(), 1, sequence, work.tx.now()));
    work.data.put("outputSequence", sequence);
    var runId = work.turn.id();
    // 实时推送只加速显示，失败不影响已提交的事件与 ACK。
    work.afterCommit(
        () -> {
          try {
            realtime.appendAll(List.copyOf(events));
          } catch (RuntimeException failure) {
            log.warn("Failed to publish Local turn output for {}", runId, failure);
          }
        });
  }
}
