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
          EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
          EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
          EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE,
          EnvironmentCapabilityIds.AGENT_CONTEXT,
          EnvironmentCapabilityIds.HOST_DIRECTORIES);

  static List<EnvironmentCapabilityDescriptor> descriptors() {
    return IDS.stream().map(EnvironmentCapabilityCatalog::require).toList();
  }
}
