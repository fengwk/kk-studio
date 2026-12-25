package fun.fengwk.kkstudio.harness.spi;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.Session;

/**
 * 单条命令接受前的窄 preflight 端口：在 store 事务内、幂等重放检查之后、任何 durable command 写入之前被调用（只对全新输入调用），返回最终持久化形态 的
 * payload。入参 {@code session} 是已通过事务校验的持久化 Session；命令的幂等键与请求指纹由调用方保留原值。
 *
 * <p>应用 use-case 用它把瞬时 ATTACHMENT 内容物化为 durable RESOURCE（同一外事务内锁定 READY upload、写入 session blob
 * ref、retain blob、删除已消费 upload）；任何失败向上传播使整个接受事务回滚。实现不得自行开启新事务。
 *
 * <p>它是外部物化端口：Runtime 只以调用参数的形式接收（{@code HarnessRuntime#submitTurn} 与 {@code
 * HarnessRuntime#spawn}），既不持有实现，也不把它放进 Harness 的请求值对象。
 */
@FunctionalInterface
public interface AcceptancePreflight {

  /** 恒等 preflight：原样返回入参（纯非附件命令路径）。 */
  AcceptancePreflight IDENTITY = (session, input) -> input;

  ThreadCommandPayload prepare(Session session, ThreadCommandPayload input);
}
