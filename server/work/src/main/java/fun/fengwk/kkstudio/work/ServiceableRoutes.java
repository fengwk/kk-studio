package fun.fengwk.kkstudio.work;

/** 在 claim 的物理事务内查询当前节点可服务的不透明路由键集合；实现不得开启独立事务。 */
@FunctionalInterface
public interface ServiceableRoutes {
  Long[] find();
}
