package fun.fengwk.kkstudio.ide.daemon;

import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeResult;

/** 一条已完成等待的 IDE 命令结果，以及命令进入传输时该连接背后的 Daemon 实例代际。 */
public record IdeCall(IdeResult reply, DaemonConnectionIdentity identity) {}
