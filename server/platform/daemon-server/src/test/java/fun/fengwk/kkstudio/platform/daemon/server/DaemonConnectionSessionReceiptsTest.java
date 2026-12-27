package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ROUTE_GENERATION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.FakeControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

class DaemonConnectionSessionReceiptsTest {

  private static final UUID INSTANCE = UUID.fromString(INSTANCE_ID);
  private static final String REQUEST_ID = new UUID(0L, 1L).toString();
  private static final String OTHER_REQUEST_ID = new UUID(0L, 2L).toString();
  private static final EnvOperationKey COPY =
      EnvOperationKey.newBuilder()
          .setKind(EnvOperationKey.Kind.COPY)
          .setOperationId(new UUID(0L, 3L).toString())
          .setSourceExecutionId(new UUID(0L, 4L).toString())
          .setControlId(new UUID(0L, 5L).toString())
          .build();
  private static final EnvOperationReceiptQuery QUERY =
      EnvOperationReceiptQuery.newBuilder().setRequestId(REQUEST_ID).addOperations(COPY).build();

  @Test
  void sendsReceiptQueryOnlyOnTheExactReadyRoute() {
    // A route must be READY, and either part of a stale identity must prevent sending.
    Fixture fixture = new Fixture();
    assertTrue(query(fixture, QUERY).isEmpty());
    FakeControlChannel channel = fixture.openSession("receipt-route");
    assertTrue(query(fixture, QUERY).isEmpty());
    fixture.receiveReady(channel);

    assertTrue(
        fixture
            .server
            .queryEnvOperationReceipts(
                ENVIRONMENT_ID, UUID.fromString(OTHER_INSTANCE_ID), ROUTE_GENERATION, QUERY)
            .isEmpty());
    assertTrue(
        fixture
            .server
            .queryEnvOperationReceipts(ENVIRONMENT_ID, INSTANCE, new UUID(0L, 6L), QUERY)
            .isEmpty());
    assertEquals(0, channel.countOf(MessageType.ENV_OPERATION_RECEIPT_QUERY));

    var pending = query(fixture, QUERY).orElseThrow();
    assertEquals(
        Envelope.newBuilder()
            .setMessageType(MessageType.ENV_OPERATION_RECEIPT_QUERY)
            .setEnvironmentId(ENVIRONMENT_ID.value().toString())
            .setEnvOperationReceiptQuery(QUERY)
            .build(),
        channel.lastEnvelope());
    Envelope result = receiptResult(REQUEST_ID, COPY);
    fixture.receive(channel, result);
    assertEquals(result.getEnvOperationReceiptResult(), pending.resultNow());
  }

  @Test
  void completesOnlyForMatchingResultAndIgnoresLateDuplicate() throws Exception {
    // A wrong request ID cannot consume the exchange; duplicate replies after completion are
    // harmless.
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("receipt-result");
    var pending = query(fixture, QUERY).orElseThrow();
    var anotherQuery = QUERY.toBuilder().setRequestId(OTHER_REQUEST_ID).build();
    assertTrue(query(fixture, anotherQuery).isEmpty());
    assertEquals(1, channel.countOf(MessageType.ENV_OPERATION_RECEIPT_QUERY));

    fixture.receive(channel, receiptResult(OTHER_REQUEST_ID, COPY));
    assertFalse(pending.isDone());
    Envelope matching = receiptResult(REQUEST_ID, COPY);
    fixture.receive(channel, matching);
    assertEquals(matching.getEnvOperationReceiptResult(), pending.get(1, TimeUnit.SECONDS));

    fixture.receive(channel, matching);
    assertFalse(channel.closed());
    assertEquals(0, channel.countOf(MessageType.ERROR));
    var next = query(fixture, anotherQuery).orElseThrow();
    Envelope nextResult = receiptResult(OTHER_REQUEST_ID, COPY);
    fixture.receive(channel, nextResult);
    assertEquals(nextResult.getEnvOperationReceiptResult(), next.get(1, TimeUnit.SECONDS));
  }

  @Test
  void mismatchedOperationKeyFailsPendingExchangeAndClosesConnection() {
    // A correlated reply with the wrong operation is a protocol error, not a receipt.
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("receipt-protocol-error");
    var pending = query(fixture, QUERY).orElseThrow();
    var wrongKey = COPY.toBuilder().setOperationId(new UUID(0L, 7L).toString()).build();

    fixture.receive(channel, receiptResult(REQUEST_ID, wrongKey));

    assertTrue(pending.isCancelled());
    assertEquals(MessageType.ERROR, channel.lastEnvelope().getMessageType());
    assertEquals(1, channel.closeAfterFlushCount());
    assertTrue(channel.closed());
  }

  @Test
  void connectionCloseCancelsPendingExchange() {
    // A transport loss must wake the receipt consumer without waiting for the query timeout.
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("receipt-disconnect");
    var pending = query(fixture, QUERY).orElseThrow();

    fixture.close(channel);

    assertTrue(pending.isCancelled());
    assertTrue(channel.closed());
    assertTrue(query(fixture, QUERY).isEmpty());
  }

  @Test
  void timeoutReleasesSlotAndLateResultCannotConsumeNextRequest() throws Exception {
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("receipt-timeout");
    var pending = query(fixture, QUERY).orElseThrow();
    var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
    assertInstanceOf(TimeoutException.class, failure.getCause());

    var next =
        query(fixture, QUERY.toBuilder().setRequestId(OTHER_REQUEST_ID).build()).orElseThrow();
    fixture.receive(channel, receiptResult(REQUEST_ID, COPY));
    assertFalse(next.isDone());
    Envelope matching = receiptResult(OTHER_REQUEST_ID, COPY);
    fixture.receive(channel, matching);
    assertEquals(matching.getEnvOperationReceiptResult(), next.resultNow());
  }

  @Test
  void concurrentCloseDoesNotWaitForCancellationCallbackOrRepeatCleanup() throws Exception {
    Fixture fixture = new Fixture();
    FakeControlChannel channel = fixture.connectReady("receipt-concurrent-close");
    var session = fixture.sessionOf(channel);
    var pending = query(fixture, QUERY).orElseThrow();
    var cancelling = new CompletableFuture<Void>();
    var resume = new CompletableFuture<Void>();
    pending.whenComplete(
        (result, failure) -> {
          cancelling.complete(null);
          resume.join();
        });
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = executor.submit(session::closed);
      try {
        cancelling.get(5, TimeUnit.SECONDS);
        executor.submit(session::close).get(5, TimeUnit.SECONDS);
        assertFalse(session.isReady());
        assertTrue(pending.isCancelled());
        assertEquals(0, channel.closeCount());
      } finally {
        resume.complete(null);
      }
      first.get(5, TimeUnit.SECONDS);
    }
    session.closed();
    assertEquals(1, channel.closeCount());
  }

  private static Optional<CompletableFuture<EnvOperationReceiptResult>> query(
      Fixture fixture, EnvOperationReceiptQuery query) {
    return fixture.server.queryEnvOperationReceipts(
        ENVIRONMENT_ID, INSTANCE, ROUTE_GENERATION, query);
  }

  private static Envelope receiptResult(String requestId, EnvOperationKey key) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ENV_OPERATION_RECEIPT_RESULT)
        .setEnvironmentId(ENVIRONMENT_ID.value().toString())
        .setEnvOperationReceiptResult(
            EnvOperationReceiptResult.newBuilder()
                .setRequestId(requestId)
                .addReceipts(
                    EnvOperationReceipt.newBuilder()
                        .setOperation(key)
                        .setCopy(EnvOperationReceipt.CopyOutcome.COMPLETE)))
        .build();
  }
}
