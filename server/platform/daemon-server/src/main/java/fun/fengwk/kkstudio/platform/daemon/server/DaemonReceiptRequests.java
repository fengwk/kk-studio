package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceipt;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptQuery;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationReceiptResult;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** 每个会话至多一个在途查询。登记、摘取、超时均使用同一会话状态锁；完成通知不持锁。 */
final class DaemonReceiptRequests {
  private final DaemonConnectionSession session;
  private final ReentrantLock stateLock;
  private ReceiptExchange receiptExchange;

  DaemonReceiptRequests(DaemonConnectionSession session) {
    this.session = session;
    this.stateLock = session.stateLock();
  }

  private record ReceiptExchange(
      EnvOperationReceiptQuery query, CompletableFuture<EnvOperationReceiptResult> result) {}

  /** 调用方须持有 stateLock；摘取后不触发回调。 */
  CompletableFuture<EnvOperationReceiptResult> detach() {
    var pending = receiptExchange;
    receiptExchange = null;
    return pending == null ? null : pending.result();
  }

  /** 调用方须持有 stateLock。 */
  boolean pending() {
    return receiptExchange != null && !receiptExchange.result().isDone();
  }

  CompletableFuture<EnvOperationReceiptResult> await(EnvOperationReceiptQuery query) {
    var exchange = new ReceiptExchange(query, new CompletableFuture<>());
    receiptExchange = exchange;
    exchange
        .result()
        .orTimeout(2, TimeUnit.SECONDS)
        .whenComplete(
            (result, error) -> {
              stateLock.lock();
              try {
                if (receiptExchange == exchange) {
                  receiptExchange = null;
                }
              } finally {
                stateLock.unlock();
              }
            });
    return exchange.result();
  }

  void accept(EnvOperationReceiptResult result, List<Runnable> deferred) {
    ReceiptExchange exchange;
    stateLock.lock();
    try {
      exchange = receiptExchange;
      if (exchange == null
          || exchange.result().isDone()
          || !exchange.query().getRequestId().equals(result.getRequestId())
          || !session.isCurrent()) {
        return;
      }
      if (!exchange
          .query()
          .getOperationsList()
          .equals(
              result.getReceiptsList().stream().map(EnvOperationReceipt::getOperation).toList())) {
        throw new ControlProtocolException("env operation receipt keys do not match request");
      }
      receiptExchange = null;
    } finally {
      stateLock.unlock();
    }
    deferred.add(() -> exchange.result().complete(result));
  }
}
