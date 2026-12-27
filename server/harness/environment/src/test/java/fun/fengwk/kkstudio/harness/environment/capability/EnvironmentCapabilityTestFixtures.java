package fun.fengwk.kkstudio.harness.environment.capability;

import java.util.List;

final class EnvironmentCapabilityTestFixtures {
  private EnvironmentCapabilityTestFixtures() {}

  static final List<EnvironmentCapabilityId> IDS =
      List.of(
          EnvironmentCapabilityIds.FS_READ,
          EnvironmentCapabilityIds.FS_WRITE,
          EnvironmentCapabilityIds.FS_EDIT,
          EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
          EnvironmentCapabilityIds.FS_WRITE_PREVIEW,
          EnvironmentCapabilityIds.PROCESS_EXEC,
          EnvironmentCapabilityIds.FS_GREP,
          EnvironmentCapabilityIds.FS_FIND_FILES,
          EnvironmentCapabilityIds.AGENT_CONTEXT,
          EnvironmentCapabilityIds.HOST_DIRECTORIES,
          EnvironmentCapabilityIds.HOST_WORKSPACE);

  static List<EnvironmentCapabilityDescriptor> descriptors() {
    return IDS.stream().map(EnvironmentCapabilityCatalog::require).toList();
  }
}
