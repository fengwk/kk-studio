package fun.fengwk.kkstudio.platform.harness.local;

import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Answer;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Attach;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Authorization;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Connection;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Control;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Event;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.EventKind;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.History;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.NoStart;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.PreparedPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Route;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Snapshot;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Start;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.State;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway.Steer;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalNoStartEvidence;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTempReference;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAbort;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAnswer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnApprove;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAttach;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnHistory;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnStart;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnSteer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnStopJob;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionOwnership;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Adapts the owner-node Daemon local-turn protocol to the harness worker gateway. */
public final class DaemonLocalTurnGateway implements LocalTurnGateway {
  private static final Duration CONTROL_TIMEOUT = Duration.ofSeconds(12);

  private final EnvironmentLocalTurnClients clients;

  private final ExecutionOwnership ownership;

  public DaemonLocalTurnGateway(EnvironmentLocalTurnClients clients, ExecutionOwnership ownership) {
    this.ownership = ownership;
    this.clients = clients;
  }

  @Override
  public Optional<Connection> connect(Long environmentId) {
    return clients
        .localTurn(environmentId)
        .map(
            client -> {
              LocalTurnRouteIdentity identity = client.routeIdentity();
              if (!environmentId.equals(identity.environmentId())) {
                throw new IllegalStateException("Local-turn client belongs to another Environment");
              }
              return new DaemonConnection(client, route(identity));
            });
  }

  static Snapshot snapshot(LocalTurnResult result) {
    return new Snapshot(
        state(result.getState()),
        history(result.getHistory()),
        result.getStreamEpoch(),
        result.getAckedCursor(),
        result.getLastCursor(),
        result.getErrorCode(),
        result.getControlReceiptJson(),
        result.getQuestionId(),
        result.hasTerminal() ? result.getTerminal().getEventJson() : null,
        result.hasExit() && result.getExit().getConfirmed(),
        noStart(result.getNoStartEvidence()));
  }

  static Event event(AgentTurnEvent event) {
    EventKind kind;
    String json = null;
    boolean exited = false;
    switch (event.getBodyCase()) {
      case RUNTIME_EVENT_JSON -> {
        kind = EventKind.RECORD;
        json = event.getRuntimeEventJson();
      }
      case TERMINAL -> {
        kind = EventKind.TERMINAL;
        json = event.getTerminal().getEventJson();
      }
      case EXIT -> {
        kind = EventKind.EXIT;
        exited = event.getExit().getConfirmed();
      }
      case BODY_NOT_SET -> throw new IllegalArgumentException("Agent turn event body is required");
      default -> throw new IllegalArgumentException("Unknown Agent turn event body");
    }
    return new Event(
        event.getRunId(), event.getStreamEpoch(), event.getCursor(), kind, json, exited);
  }

  private static Route route(LocalTurnRouteIdentity identity) {
    return new Route(
        identity.environmentId(),
        UUID.fromString(identity.daemonInstanceId()),
        identity.routeGeneration());
  }

  private LocalLaunchAuthorization authorization(Authorization authorization, Long environmentId) {
    return LocalLaunchAuthorization.newBuilder()
        .setExecutionId(authorization.executionId())
        .setControlId(authorization.controlId())
        .setEnvironmentOwner(
            ownership.ownsEnvironment(
                authorization.executionId(), authorization.controlId(), environmentId))
        .setDaemonInstanceId(authorization.instance().toString())
        .setRouteGeneration(authorization.generation().toString())
        .setIssuedAtMillis(authorization.issuedAtMillis())
        .build();
  }

  private static LocalTempReference temp(LocalTurnGateway.Temp temp) {
    return LocalTempReference.newBuilder()
        .setEntryId(temp.entryId().toString())
        .setFilename(temp.filename())
        .build();
  }

  private static LocalTurnPlan plan(PreparedPlan prepared, boolean approvals) {
    var source = prepared.plan();
    LocalTurnPlan.Builder builder =
        LocalTurnPlan.newBuilder()
            .setRuntime(source.runtime())
            .setModel(source.model())
            .setEffort(source.effort())
            .setNativeAgent(source.nativeAgent())
            .addAllLaunchArgs(source.launchArgs())
            .setCwd(source.cwd())
            .setNativeSessionId(source.nativeSessionId())
            .setFreshSessionPrefix(source.freshSessionPrefix())
            .setAppendSystemPrompt(source.appendSystemPrompt())
            .setApprovals(approvals)
            .setInput(prepared.input().text());
    prepared.input().entries().stream()
        .map(DaemonLocalTurnGateway::temp)
        .forEach(builder::addTempEntries);
    if (prepared.handoffPath() != null) {
      builder.setHandoffFile(prepared.handoffPath());
    }
    prepared.handoffEntries().stream()
        .map(DaemonLocalTurnGateway::temp)
        .forEach(builder::addHandoffTempEntries);
    return builder.build();
  }

  private LocalTurnControl control(
      Long environmentId, Long runId, String requestId, Long executionId, Control action) {
    LocalTurnControl.Builder builder =
        LocalTurnControl.newBuilder().setRunId(runId).setRequestId(requestId);
    if (action instanceof Attach attach) {
      builder.setAttach(
          LocalTurnAttach.newBuilder()
              .setAuthorization(authorization(attach.authorization(), environmentId))
              .setStreamEpoch(attach.epoch())
              .setCommittedCursor(attach.cursor())
              .setSealIfUnstarted(attach.seal()));
    } else if (action instanceof Start start) {
      LocalTurnPlan plan = plan(start.plan(), start.approvals());
      var launch =
          LocalTurnStart.newBuilder()
              .setAuthorization(authorization(start.authorization(), environmentId))
              .setPlan(plan);
      if (start.plan().plan().compact()) {
        builder.setCompact(launch);
      } else {
        builder.setStart(launch);
      }
    } else if (action instanceof LocalTurnGateway.Abort) {
      builder.setAbort(LocalTurnAbort.newBuilder().setExecutionId(executionId));
    } else if (action instanceof Answer answer) {
      builder
          .setReceiptOnly(answer.receiptOnly())
          .setAnswer(
              LocalTurnAnswer.newBuilder()
                  .setExecutionId(executionId)
                  .setQuestionId(answer.question())
                  .setAnswerJson(answer.json()));
    } else if (action instanceof LocalTurnGateway.Approve approve) {
      builder.setApprove(
          LocalTurnApprove.newBuilder()
              .setExecutionId(executionId)
              .setApprovalId(approve.approvalId())
              .setDecision(
                  approve.allow()
                      ? LocalTurnApprove.Decision.ALLOW
                      : LocalTurnApprove.Decision.DENY)
              .setReason(approve.reason()));
    } else if (action instanceof LocalTurnGateway.StopJob stop) {
      builder.setStopJob(
          LocalTurnStopJob.newBuilder().setExecutionId(executionId).setJobId(stop.jobId()));
    } else if (action instanceof Steer steer) {
      var input =
          LocalTurnSteer.newBuilder().setExecutionId(executionId).setInput(steer.input().text());
      steer.input().entries().stream()
          .map(DaemonLocalTurnGateway::temp)
          .forEach(input::addTempEntries);
      builder.setReceiptOnly(steer.receiptOnly()).setSteer(input);
    } else {
      throw new IllegalArgumentException("Unsupported Local turn control: " + action);
    }
    return builder.build();
  }

  private static State state(LocalTurnState state) {
    return switch (state) {
      case LOCAL_TURN_UNKNOWN -> State.UNKNOWN;
      case LOCAL_TURN_NOT_STARTED -> State.NOT_STARTED;
      case LOCAL_TURN_ACCEPTED -> State.ACCEPTED;
      case LOCAL_TURN_RUNNING -> State.RUNNING;
      case LOCAL_TURN_LOGICAL_END -> State.LOGICAL_END;
      case LOCAL_TURN_EXITED -> State.EXITED;
      case UNRECOGNIZED -> throw new IllegalArgumentException("Unknown Local turn state");
    };
  }

  private static History history(LocalTurnHistory history) {
    return switch (history) {
      case LOCAL_HISTORY_UNAVAILABLE -> History.UNAVAILABLE;
      case LOCAL_HISTORY_COMPLETE -> History.COMPLETE;
      case LOCAL_HISTORY_TRIMMED -> History.TRIMMED;
      case LOCAL_HISTORY_EXPIRED -> History.EXPIRED;
      case LOCAL_HISTORY_EPOCH_MISMATCH -> History.EPOCH_MISMATCH;
      case UNRECOGNIZED -> throw new IllegalArgumentException("Unknown Local turn history");
    };
  }

  private static NoStart noStart(LocalNoStartEvidence evidence) {
    return switch (evidence) {
      case LOCAL_NO_START_UNSPECIFIED -> NoStart.UNSPECIFIED;
      case LOCAL_NO_START_DEFINITIVE_REJECTION -> NoStart.DEFINITIVE_REJECTION;
      case LOCAL_NO_START_SEALED -> NoStart.SEALED;
      case LOCAL_NO_START_PRE_PROCESS_FAILURE -> NoStart.PRE_PROCESS_FAILURE;
      case UNRECOGNIZED -> throw new IllegalArgumentException("Unknown Local no-start evidence");
    };
  }

  private final class DaemonConnection implements Connection {
    private final EnvironmentLocalTurnClient client;
    private final Route route;

    private DaemonConnection(EnvironmentLocalTurnClient client, Route route) {
      this.client = client;
      this.route = route;
    }

    @Override
    public Route route() {
      return route;
    }

    @Override
    public Snapshot exchange(Long runId, String requestId, Long executionId, Control action)
        throws IOException, InterruptedException {
      LocalTurnControl request =
          control(route.environmentId(), runId, requestId, executionId, action);
      Envelope envelope =
          Envelope.newBuilder()
              .setEnvironmentId(route.environmentId())
              .setMessageType(MessageType.LOCAL_TURN_CONTROL)
              .setLocalTurnControl(request)
              .build();
      ControlProtocolValidator.validate(envelope);
      if (envelope.getSerializedSize() > ControlFraming.MAX_MESSAGE_BYTES) {
        throw new IOException("Local turn control exceeds the control message size limit");
      }
      LocalTurnResult result;
      try {
        result =
            client
                .exchange(request, CONTROL_TIMEOUT)
                .get(CONTROL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      } catch (ExecutionException failure) {
        throw new IOException("Local turn control failed", failure.getCause());
      } catch (TimeoutException timeout) {
        throw new IOException("Local turn control timed out", timeout);
      }
      if (!runId.equals(result.getRunId())
          || !requestId.equals(result.getRequestId())
          || !executionId.equals(result.getExecutionId())) {
        throw new IOException("Daemon returned a Local turn result with different identities");
      }
      return snapshot(result);
    }

    @Override
    public Stream subscribe(Long runId, Long executionId, String epoch, long cursor)
        throws IOException {
      AgentTurnOpen open =
          AgentTurnOpen.newBuilder()
              .setRunId(runId)
              .setExecutionId(executionId)
              .setStreamEpoch(epoch)
              .setCommittedCursor(cursor)
              .build();
      AgentTurnSubscription subscription = client.subscribe(open);
      return new DaemonStream(subscription, runId, epoch);
    }
  }

  private static final class DaemonStream implements Stream {
    private final AgentTurnSubscription subscription;
    private final Long runId;
    private final String epoch;

    private DaemonStream(AgentTurnSubscription subscription, Long runId, String epoch) {
      this.subscription = subscription;
      this.runId = runId;
      this.epoch = epoch;
    }

    @Override
    public Event read() throws IOException {
      AgentTurnEvent event = subscription.readEvent();
      Event mapped;
      try {
        mapped = event(event);
      } catch (IllegalArgumentException invalid) {
        throw new IOException("Daemon returned an invalid Local turn event", invalid);
      }
      if (!runId.equals(mapped.runId()) || !epoch.equals(mapped.epoch())) {
        throw new IOException("Daemon returned a Local turn event with different identities");
      }
      return mapped;
    }

    @Override
    public void acknowledge(long cursor) throws IOException {
      subscription.acknowledge(cursor);
    }

    @Override
    public void finish() throws IOException {
      subscription.finish();
    }

    @Override
    public void close() {
      subscription.close();
    }
  }
}
