package fun.fengwk.kkstudio.platform.environment.preparation;

import java.util.List;

/** Immutable host-discovered skills and project/user rules frozen for one agent turn. */
public record HostAgentContext(List<Skill> skills, List<Rule> rules) {

  public static final HostAgentContext EMPTY = new HostAgentContext(List.of(), List.of());

  public HostAgentContext {
    skills = List.copyOf(skills);
    rules = List.copyOf(rules);
  }

  public record Skill(String name, String description, String path) {}

  public record Rule(String path, String content) {}
}
