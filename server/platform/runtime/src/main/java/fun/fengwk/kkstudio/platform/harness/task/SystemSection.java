package fun.fengwk.kkstudio.platform.harness.task;

import java.util.Arrays;

/** 持久化段落名称与正文来源；新增生成段落必须声明其归属。 */
public enum SystemSection {
  ROLE("1-role", Owner.AGENT),
  HARNESS("2-harness", Owner.ACTOR),
  SKILLS("4-skills", Owner.ENVIRONMENT),
  SUBAGENTS("5-subagents", Owner.ACTOR),
  HOST_RULES("6-host-rules", Owner.ENVIRONMENT),
  RULES("7-rules", Owner.ACTOR),
  ENVIRONMENT("8-environment", Owner.ACTOR),
  PLATFORM("platform", Owner.ACTOR);

  public enum Owner {
    AGENT,
    ENVIRONMENT,
    ACTOR
  }

  private final String key;
  private final Owner owner;

  SystemSection(String key, Owner owner) {
    this.key = key;
    this.owner = owner;
  }

  public String key() {
    return key;
  }

  public Owner owner() {
    return owner;
  }

  public static SystemSection find(String key) {
    return Arrays.stream(values())
        .filter(section -> section.key.equals(key))
        .findFirst()
        .orElse(null);
  }
}
