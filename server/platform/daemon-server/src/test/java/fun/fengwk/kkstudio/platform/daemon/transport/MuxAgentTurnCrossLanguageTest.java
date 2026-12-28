package fun.fengwk.kkstudio.platform.daemon.transport;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityHandshake;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilitySelection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAnswer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAttach;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnStart;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnSteer;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.ReadyLocalTurnClientFixture;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the production local-turn client against the Go Noise Mux fixture. */
@EnabledIfEnvironmentVariable(named = "LOCAL_TURN_TEST_PEER", matches = ".+")
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxAgentTurnCrossLanguageTest {
  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final String DAEMON_INSTANCE_ID = "22222222-2222-4222-8222-222222222222";
  private static final String ROUTE_GENERATION = "33333333-3333-4333-8333-333333333333";
  private static final String CONTROL_ID = "44444444-4444-4444-8444-444444444444";
  private static final String EXECUTION_ID = "55555555-5555-4555-8555-555555555555";

  @TempDir Path workdir;

  @Test
  void startAttachQuestionAndTerminalStreamInterop() throws Exception {
    var studioKeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair();
    var studioKey = studioKeyPair.getPrivate();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(10000);
      Path cwd = workdir.resolve("go-workdir");
      Path peerLog = workdir.resolve("local-turn-peer.log");
      Files.createDirectories(cwd);
      ProcessBuilder builder =
          new ProcessBuilder(
                  System.getenv("LOCAL_TURN_TEST_PEER"), "-test.run=^TestLocalTurnMuxInteropPeer$")
              .redirectErrorStream(true)
              .redirectOutput(peerLog.toFile());
      builder.environment().put("LOCAL_TURN_TEST_ADDR", "127.0.0.1:" + listener.getLocalPort());
      builder
          .environment()
          .put(
              "LOCAL_TURN_TEST_STUDIO_KEY",
              HexFormat.of().formatHex(X25519TestKeys.rawPublicKey(studioKeyPair.getPublic())));
      builder.environment().put("LOCAL_TURN_TEST_CWD", cwd.toRealPath().toString());
      Process peer = builder.start();
      try {
        try (Socket socket = listener.accept();
            MuxSession mux = MuxSession.respondNoise(carrier(socket), studioKey)) {
          assertEquals(
              "local-turn-fixture",
              new String(mux.awaitAuthentication().payload(), StandardCharsets.UTF_8));
          mux.authenticate(new byte[0]);
          mux.awaitReady();
          MuxStream control = mux.accept();
          assertEquals("control", control.name());
          assertEquals(0, control.parameters().length);
          control.acknowledge(new byte[0]);

          MuxStream capabilities = mux.open("capabilities", 0, new byte[0]);
          assertEquals(0, capabilities.awaitAcknowledgment().length);
          CapabilityHandshake catalog =
              CapabilityHandshake.parseFrom(
                  MuxMessages.read(capabilities.input(), ControlFraming.MAX_MESSAGE_BYTES));
          assertTrue(catalog.hasCatalog());
          assertTrue(
              catalog.getCatalog().getEntriesList().stream()
                  .anyMatch(entry -> entry.getName().equals("local-agent")));
          MuxMessages.write(
              capabilities.output(),
              CapabilityHandshake.newBuilder()
                  .setSelection(CapabilitySelection.newBuilder().addEnabled("local-agent"))
                  .build()
                  .toByteArray(),
              ControlFraming.MAX_MESSAGE_BYTES);
          CapabilityHandshake applied =
              CapabilityHandshake.parseFrom(
                  MuxMessages.read(capabilities.input(), ControlFraming.MAX_MESSAGE_BYTES));
          assertTrue(applied.hasApplied());

          var timers = Executors.newSingleThreadScheduledExecutor();
          var controlChannel =
              new DaemonMuxControlChannel(mux, capabilities, timers, false, mux::close);
          EnvironmentAgentTurnStreams agentTurnStreams = open -> MuxAgentTurnStream.open(mux, open);
          AtomicBoolean stopping = new AtomicBoolean();
          AtomicBoolean startReplyDropped = new AtomicBoolean();
          AtomicReference<String> startRequestId = new AtomicReference<>();
          AtomicReference<LocalTurnResult> droppedStartReply = new AtomicReference<>();
          AtomicReference<String> steerRequestId = new AtomicReference<>();
          AtomicBoolean steerReplyDropped = new AtomicBoolean();
          var droppedSteerReply = new AtomicReference<LocalTurnResult>();
          CountDownLatch startReplyDiscarded = new CountDownLatch(1);
          AtomicReference<Throwable> controlReadFailure = new AtomicReference<>();
          try (ReadyLocalTurnClientFixture ready =
              new ReadyLocalTurnClientFixture(
                  ENVIRONMENT_ID, DAEMON_INSTANCE_ID, controlChannel, agentTurnStreams)) {
            Thread controlReader =
                Thread.startVirtualThread(
                    () -> {
                      try {
                        while (!stopping.get()) {
                          Envelope envelope = readControlFrame(capabilities.input());
                          if (envelope.getMessageType() == MessageType.LOCAL_TURN_RESULT
                              && envelope
                                  .getLocalTurnResult()
                                  .getRequestId()
                                  .equals(startRequestId.get())
                              && startReplyDropped.compareAndSet(false, true)) {
                            droppedStartReply.set(envelope.getLocalTurnResult());
                            startReplyDiscarded.countDown();
                          } else if (envelope.getMessageType() == MessageType.LOCAL_TURN_RESULT
                              && envelope
                                  .getLocalTurnResult()
                                  .getRequestId()
                                  .equals(steerRequestId.get())
                              && steerReplyDropped.compareAndSet(false, true)) {
                            droppedSteerReply.set(envelope.getLocalTurnResult());
                          } else {
                            ready.receive(envelope);
                          }
                        }
                      } catch (EOFException expectedAfterPeerClose) {
                        // EOF is expected when the peer closes after all control replies are sent.
                      } catch (Throwable error) {
                        if (!stopping.get() && peer.isAlive()) {
                          controlReadFailure.compareAndSet(null, error);
                        }
                      }
                    });
            try {
              var client = ready.client();
              String requestId = UUID.randomUUID().toString();
              startRequestId.set(requestId);
              LocalTurnControl start =
                  LocalTurnControl.newBuilder()
                      .setRunId(CONTROL_ID)
                      .setRequestId(requestId)
                      .setStart(
                          LocalTurnStart.newBuilder()
                              .setPlan(
                                  LocalTurnPlan.newBuilder()
                                      .setRuntime("claude")
                                      .setCwd(cwd.toRealPath().toString())
                                      .setInput("fixture input")
                                      .setNativeSessionId("saved-session")
                                      .setNativeAgent("fixture-profile"))
                              .setAuthorization(
                                  LocalLaunchAuthorization.newBuilder()
                                      .setControlId("66666666-6666-4666-8666-666666666666")
                                      .setExecutionId(EXECUTION_ID)
                                      .setDaemonInstanceId(DAEMON_INSTANCE_ID)
                                      .setRouteGeneration(ROUTE_GENERATION)
                                      .setIssuedAtMillis(Instant.now().toEpochMilli())))
                      .build();
              var startCall = client.exchange(start, Duration.ofSeconds(10));
              assertTrue(
                  startReplyDiscarded.await(15, TimeUnit.SECONDS),
                  "Go peer did not send the accepted START response");
              LocalTurnResult droppedReply = droppedStartReply.get();
              assertTrue(droppedReply != null, "START response was not captured before discard");
              assertEquals(CONTROL_ID, droppedReply.getRunId());
              assertEquals(requestId, droppedReply.getRequestId());
              assertTrue(droppedReply.getErrorCode().isEmpty(), droppedReply.getErrorCode());
              ExecutionException lostStartFailure =
                  assertThrows(ExecutionException.class, () -> startCall.get(11, TimeUnit.SECONDS));
              assertTrue(
                  lostStartFailure.getCause() instanceof TimeoutException,
                  "discarded START response should leave the request timed out");
              assertTrue(startReplyDropped.get(), "START response was not discarded");

              LocalTurnResult attach = null;
              for (int attempt = 0; attempt < 30; attempt++) {
                attach =
                    client
                        .exchange(
                            LocalTurnControl.newBuilder()
                                .setRunId(CONTROL_ID)
                                .setRequestId(UUID.randomUUID().toString())
                                .setAttach(
                                    LocalTurnAttach.newBuilder()
                                        .setAuthorization(start.getStart().getAuthorization())
                                        .setStreamEpoch("")
                                        .setCommittedCursor(0))
                                .build(),
                            Duration.ofSeconds(10))
                        .get(11, TimeUnit.SECONDS);
                assertTrue(attach.getErrorCode().isEmpty(), attach.getErrorCode());
                if (!attach.getStreamEpoch().isEmpty()) {
                  break;
                }
                Thread.sleep(100);
              }
              assertTrue(
                  attach != null && !attach.getStreamEpoch().isEmpty(), "stream epoch not ready");

              String questionId = null;
              long questionCursor = 0;
              try (AgentTurnSubscription subscription =
                  client.subscribe(
                      AgentTurnOpen.newBuilder()
                          .setRunId(CONTROL_ID)
                          .setExecutionId(EXECUTION_ID)
                          .setStreamEpoch(attach.getStreamEpoch())
                          .setCommittedCursor(0)
                          .build())) {
                while (questionId == null) {
                  AgentTurnEvent event = subscription.readEvent();
                  assertTrue(event.hasRuntimeEventJson(), "question must be a runtime event");
                  JsonNode json = new JsonMapper().readTree(event.getRuntimeEventJson());
                  if ("question".equals(json.path("type").asString())) {
                    questionId = json.path("requestId").asString();
                    // Simulate a committed question whose ACK was lost during disconnect.
                    questionCursor = event.getCursor();
                  } else {
                    subscription.acknowledge(event.getCursor());
                  }
                }
              }
              assertTrue(!questionId.isBlank(), "Go fixture emitted a question without an id");
              assertTrue(questionCursor > 0, "question cursor must be nonzero");

              LocalTurnResult resumedAttach =
                  client
                      .exchange(
                          LocalTurnControl.newBuilder()
                              .setRunId(CONTROL_ID)
                              .setRequestId(UUID.randomUUID().toString())
                              .setAttach(
                                  LocalTurnAttach.newBuilder()
                                      .setAuthorization(start.getStart().getAuthorization())
                                      .setStreamEpoch(attach.getStreamEpoch())
                                      .setCommittedCursor(questionCursor))
                              .build(),
                          Duration.ofSeconds(10))
                      .get(11, TimeUnit.SECONDS);
              assertTrue(resumedAttach.getErrorCode().isEmpty(), resumedAttach.getErrorCode());
              assertEquals(attach.getStreamEpoch(), resumedAttach.getStreamEpoch());
              assertEquals(questionId, resumedAttach.getQuestionId());
              assertTrue(resumedAttach.getAckedCursor() < questionCursor, "ATTACH must not ACK");

              // Drop the RPC receipt after native delivery; replay the exact journal key.
              steerRequestId.set(UUID.randomUUID().toString());
              var steer =
                  LocalTurnControl.newBuilder()
                      .setRunId(CONTROL_ID)
                      .setRequestId(steerRequestId.get())
                      .setSteer(
                          LocalTurnSteer.newBuilder()
                              .setExecutionId(EXECUTION_ID)
                              .setInput("fixture steer"))
                      .build();
              var lostSteer = client.exchange(steer, Duration.ofSeconds(3));
              var lostSteerFailure =
                  assertThrows(ExecutionException.class, () -> lostSteer.get(4, TimeUnit.SECONDS));
              assertTrue(lostSteerFailure.getCause() instanceof TimeoutException);
              var recorded = droppedSteerReply.get();
              assertTrue(recorded != null && recorded.getErrorCode().isEmpty());
              var steerReceipt =
                  client.exchange(steer, Duration.ofSeconds(5)).get(6, TimeUnit.SECONDS);
              assertEquals(recorded.getControlReceiptJson(), steerReceipt.getControlReceiptJson());
              assertEquals(
                  "accepted",
                  new JsonMapper()
                      .readTree(steerReceipt.getControlReceiptJson())
                      .path("kind")
                      .asString());

              LocalTurnControl answer =
                  LocalTurnControl.newBuilder()
                      .setRunId(CONTROL_ID)
                      .setRequestId(UUID.randomUUID().toString())
                      .setAnswer(
                          LocalTurnAnswer.newBuilder()
                              .setExecutionId(EXECUTION_ID)
                              .setQuestionId(questionId)
                              .setAnswerJson(
                                  "{\"kind\":\"answered\",\"answers\":{\"Continue?\":{\"text\":\"Yes\"}}}"))
                      .build();
              LocalTurnResult answerReply =
                  client.exchange(answer, Duration.ofSeconds(15)).get(16, TimeUnit.SECONDS);
              assertTrue(answerReply.getErrorCode().isEmpty(), answerReply.getErrorCode());
              assertEquals(
                  "answered",
                  new JsonMapper()
                      .readTree(answerReply.getControlReceiptJson())
                      .path("kind")
                      .asString());

              try (AgentTurnSubscription subscription =
                  client.subscribe(
                      AgentTurnOpen.newBuilder()
                          .setRunId(CONTROL_ID)
                          .setExecutionId(EXECUTION_ID)
                          .setStreamEpoch(resumedAttach.getStreamEpoch())
                          .setCommittedCursor(questionCursor)
                          .build())) {
                boolean terminal = false;
                boolean exited = false;
                while (!exited) {
                  AgentTurnEvent event = subscription.readEvent();
                  if (event.hasTerminal()) {
                    JsonNode json = new JsonMapper().readTree(event.getTerminal().getEventJson());
                    assertEquals("ended", json.path("type").asString());
                    terminal = true;
                  } else if (event.hasExit()) {
                    assertTrue(terminal, "ended must precede independent exit");
                    assertTrue(event.getExit().getConfirmed());
                    exited = true;
                  }
                  subscription.acknowledge(event.getCursor());
                }
                assertTrue(terminal, "Go fixture did not emit ended");
                assertTrue(
                    peer.waitFor(10, TimeUnit.SECONDS), "Go fixture did not exit after ACKs");
              }
              if (controlReadFailure.get() != null) {
                throw new AssertionError("control stream reader failed", controlReadFailure.get());
              }
            } finally {
              stopping.set(true);
              ready.close();
              timers.shutdownNow();
              controlReader.join(2000);
            }
          }
        }
        assertEquals(0, peer.exitValue(), Files.readString(peerLog));
        assertEquals("saved-session\n", Files.readString(cwd.resolve("fixture-steers")));
      } finally {
        if (peer.isAlive()) {
          peer.destroyForcibly();
          peer.waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  private static MuxTransport carrier(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    OutputStream out = socket.getOutputStream();
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return in;
      }

      @Override
      public OutputStream output() {
        return out;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }
}
