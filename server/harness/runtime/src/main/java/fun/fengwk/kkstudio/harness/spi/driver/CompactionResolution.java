package fun.fengwk.kkstudio.harness.spi.driver;

/** Driver 解析出的压缩执行计划；Runtime 只消费输出预算并创建压缩子 Thread。 */
public record CompactionResolution(long outputBudget) {

  public CompactionResolution {
    if (outputBudget <= 0L) {
      throw new IllegalArgumentException("outputBudget must be positive");
    }
  }
}
