package fun.fengwk.kkstudio.chatspace.dto;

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
