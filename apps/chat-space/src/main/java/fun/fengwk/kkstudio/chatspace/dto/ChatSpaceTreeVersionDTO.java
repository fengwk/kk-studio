package fun.fengwk.kkstudio.chatspace.dto;

public record ChatSpaceTreeVersionDTO(String treeVersion) {
  public static ChatSpaceTreeVersionDTO of(long version) {
    return new ChatSpaceTreeVersionDTO(Long.toString(version));
  }
}
