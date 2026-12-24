package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 一次资源传输的进程内绑定：申请事实与成功绑定的 uploadId 恒定；到期的 PENDING 票据只在该绑定内更新。
 *
 * <p>字段由该绑定自己的锁保护，因此同一 transfer 的票据 I/O 串行进行：成功绑定后，重复申请、续签与提交都不会创建新上传行。 绑定只在进程内存中存在，权威内容事实始终是全局上传行。
 */
final class TransferBinding {

  final DaemonResourceTicketService.TransferRequest request;
  final ReentrantLock lock = new ReentrantLock();

  /** 本次传输当前拥有的全局上传 id；申请或提交成功后固化，释放后不回执。 */
  UUID currentUploadId;

  /** 申请票据；只在非 FAILED 时缓存，FAILED 必须允许后续重试再次触达票据服务。 */
  DaemonResourceTicketService.Ticket reserveTicket;

  /** 提交票据；只在非 FAILED 时缓存。 */
  DaemonResourceTicketService.Ticket commitTicket;

  /** 已释放标记：置位后不回执、不重复释放。 */
  boolean released;

  TransferBinding(DaemonResourceTicketService.TransferRequest request) {
    this.request = Objects.requireNonNull(request, "request");
  }

  DaemonResourceTicketService.Ticket reserveTicket() {
    lock.lock();
    try {
      return reserveTicket;
    } finally {
      lock.unlock();
    }
  }

  DaemonResourceTicketService.Ticket commitTicket() {
    lock.lock();
    try {
      return commitTicket;
    } finally {
      lock.unlock();
    }
  }

  /** 瞬时失败不缓存：同一 transfer 的下一次重试必须再次触达票据服务，而不是重放失败结论。 */
  void recordFailure(boolean commit) {
    lock.lock();
    try {
      if (commit) {
        this.commitTicket = null;
      } else {
        this.reserveTicket = null;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * 核对终态结果对该上传的引用与申请事实逐字段一致，且内容已就绪。
   *
   * <p>「已就绪」= 申请去重命中或提交已成功；PENDING/FAILED 说明内容根本不可消费，属于终态早于就绪的协议违规。
   */
  void requireReadyAndMatching(ResourceRef ref) {
    lock.lock();
    try {
      if (released) {
        throw new ControlProtocolException(
            "terminal result references an upload this invocation already released");
      }
      boolean ready =
          (reserveTicket instanceof DaemonResourceTicketService.Ticket.Ready)
              || (commitTicket instanceof DaemonResourceTicketService.Ticket.Ready);
      if (!ready) {
        throw new ControlProtocolException(
            "terminal result references an upload that is not ready: " + currentUploadId);
      }
      if (!Objects.equals(request.mediaType(), ref.mediaType())
          || !Objects.equals(request.name(), ref.name())
          || request.size() != ref.size()
          || !Objects.equals(request.sha256(), ref.sha256())) {
        throw new ControlProtocolException(
            "terminal result references an upload whose properties do not match the requested"
                + " transfer: "
                + currentUploadId);
      }
    } finally {
      lock.unlock();
    }
  }
}
