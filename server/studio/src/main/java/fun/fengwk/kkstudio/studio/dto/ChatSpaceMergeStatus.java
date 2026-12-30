package fun.fengwk.kkstudio.studio.dto;

public enum ChatSpaceMergeStatus {
  PREPARING,
  EXECUTING,
  COMPLETED,
  STOPPED,
  FAILED;

  public boolean isTerminal() {
    return this == COMPLETED || this == STOPPED || this == FAILED;
  }
}
