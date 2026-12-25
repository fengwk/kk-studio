package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import fun.fengwk.kkstudio.common.resource.ResourceRef;

/** 在 Harness 锁外把已验证的工具资源准备为可消费引用。 */
@FunctionalInterface
public interface ToolResourceStager {

  ResourceRef stage(String mediaType, String name, byte[] content);
}
