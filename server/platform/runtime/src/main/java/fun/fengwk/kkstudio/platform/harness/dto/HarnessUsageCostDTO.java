package fun.fengwk.kkstudio.platform.harness.dto;

import lombok.Data;

/**
 * 读取时的费用投影：云端按记录用量与当前目录价计算，estimated=false；本地直接使用原生步骤记录的费用，estimated=true。 原生费用缺失时不输出本 DTO，不推断为零。本
 * DTO 不写回历史。
 */
@Data
public class HarnessUsageCostDTO {

  /** 计价货币，来自目录价或原生步骤事实。 */
  private String currency;

  /** 精确十进制文本金额（不丢精度、不做展示舍入，展示格式由调用方决定）；求和绝不回落到浮点。 */
  private String amount;

  /** 金额由本机程序估算时为 true；按目录价计算时为 false。 */
  private boolean estimated;
}
