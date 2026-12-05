package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAnswer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAttach;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnStart;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;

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
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Interops with the Go local-turn service over the production Noise Mux wire. */
@EnabledIfEnvironmentVariable(named = "LOCAL_TURN_TEST_PEER", matches = ".+")
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxAgentTurnCrossLanguageTest {
  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final String DAEMON_INSTANCE_ID = "22222222-2222-4222-8222-222222222222";
  private static final String ROUTE_GENERATION = "33333333-3333-4333-8333-333333333333";
  private static final String TURN_ID = "44444444-4444-4444-8444-444444444444";
  private static final String EXECUTION_ID = "55555555-5555-4555-8555-555555555555";

  @TempDir Path workdir;

  @Test
  void startAttachQuestionAndTerminalStreamInterop() throws Exception {
    var studioKey = KeyPairGenerator.getInstance("X25519").generateKeyPair().getPrivate();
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
              HexFormat.of().formatHex(MuxSession.noisePublicKey(studioKey)));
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
          var timers = Executors.newSingleThreadScheduledExecutor();
          DaemonMuxControlChannel controlChannel =
              new DaemonMuxControlChannel(mux, control, timers);
          try {
            String requestId = UUID.randomUUID().toString();
            LocalTurnControl start =
                LocalTurnControl.newBuilder()
                    .setTurnId(TURN_ID)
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
                                    .setExecutionId(EXECUTION_ID)
                                    .setDaemonInstanceId(DAEMON_INSTANCE_ID)
                                    .setRouteGeneration(ROUTE_GENERATION)
                                    .setIssuedAtMillis(Instant.now().toEpochMilli())))
                    .build();
            LocalTurnResult accepted = exchange(control, controlChannel, start);
            assertEquals(TURN_ID, accepted.getTurnId());
            assertEquals(requestId, accepted.getRequestId());
            assertTrue(accepted.getErrorCode().isEmpty(), accepted.getErrorCode());

            LocalTurnResult attach = null;
            for (int attempt = 0; attempt < 30; attempt++) {
              attach =
                  exchange(
                      control,
                      controlChannel,
                      LocalTurnControl.newBuilder()
                          .setTurnId(TURN_ID)
                          .setRequestId(UUID.randomUUID().toString())
                          .setAttach(
                              LocalTurnAttach.newBuilder()
                                  .setAuthorization(start.getStart().getAuthorization())
                                  .setStreamEpoch("")
                                  .setCommittedCursor(0))
                          .build());
              assertTrue(attach.getErrorCode().isEmpty(), attach.getErrorCode());
              if (!attach.getStreamEpoch().isEmpty()) {
                break;
              }
              Thread.sleep(100);
            }
            assertTrue(
                attach != null && !attach.getStreamEpoch().isEmpty(), "stream epoch not ready");

            try (AgentTurnSubscription subscription =
                MuxAgentTurnStream.open(
                    mux,
                    AgentTurnOpen.newBuilder()
                        .setTurnId(TURN_ID)
                        .setExecutionId(EXECUTION_ID)
                        .setStreamEpoch(attach.getStreamEpoch())
                        .setCommittedCursor(0)
                        .build())) {
              boolean answered = false;
              boolean terminal = false;
              boolean exited = false;
              while (!terminal || !exited) {
                AgentTurnEvent event = subscription.readEvent();
                if (event.hasRuntimeEventJson()) {
                  JsonNode json = new JsonMapper().readTree(event.getRuntimeEventJson());
                  if (!answered && "question".equals(json.path("type").asString())) {
                    String questionId = json.path("requestId").asString();
                    LocalTurnControl answer =
                        LocalTurnControl.newBuilder()
                            .setTurnId(TURN_ID)
                            .setRequestId(UUID.randomUUID().toString())
                            .setAnswer(
                                LocalTurnAnswer.newBuilder()
                                    .setExecutionId(EXECUTION_ID)
                                    .setQuestionId(questionId)
                                    .setAnswerJson(
                                        "{\"kind\":\"answered\",\"answers\":{\"Continue?\":{\"text\":\"Yes\"}}}"))
                            .build();
                    LocalTurnResult answerReply = exchange(control, controlChannel, answer);
                    assertTrue(answerReply.getErrorCode().isEmpty(), answerReply.getErrorCode());
                    answered = true;
                  }
                } else if (event.hasTerminal()) {
                  JsonNode json = new JsonMapper().readTree(event.getTerminal().getEventJson());
                  assertEquals("turn_ended", json.path("type").asString());
                  terminal = true;
                } else if (event.hasExit()) {
                  assertTrue(event.getExit().getConfirmed());
                  exited = true;
                }
                subscription.acknowledge(event.getCursor());
              }
              assertTrue(answered, "Go fixture did not emit a question");
              assertTrue(peer.waitFor(10, TimeUnit.SECONDS), "Go fixture did not exit after ACKs");
            }
          } finally {
            controlChannel.close();
            timers.shutdownNow();
          }
        }
        assertEquals(0, peer.exitValue(), Files.readString(peerLog));
      } finally {
        if (peer.isAlive()) {
          peer.destroyForcibly();
          peer.waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  private static LocalTurnResult exchange(
      MuxStream control, DaemonMuxControlChannel channel, LocalTurnControl request)
      throws IOException {
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.LOCAL_TURN_CONTROL)
            .setEnvironmentId(ENVIRONMENT_ID.toString())
            .setLocalTurnControl(request)
            .build();
    if (channel.offer(envelope) != DaemonOfferResult.ACCEPTED) {
      throw new IOException("control offer rejected");
    }
    for (; ; ) {
      Envelope reply = ControlProtocolCodec.readFrame(control.input());
      assertEquals(MessageType.LOCAL_TURN_RESULT, reply.getMessageType());
      if (request.getRequestId().equals(reply.getLocalTurnResult().getRequestId())) {
        assertEquals(request.getTurnId(), reply.getLocalTurnResult().getTurnId());
        return reply.getLocalTurnResult();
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
