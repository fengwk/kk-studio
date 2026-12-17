package fun.fengwk.kkstudio.platform.storage.service;

import fun.fengwk.kkstudio.platform.storage.ReadDeadline;

import java.util.UUID;

/** 为不可变 Blob 原始内容幂等生成轻量预览对象。 */
public interface StorageBlobPreviewService {

  /**
   * 在给定整体截止时间内确保 Blob 的预览对象存在。
   *
   * @param deadline 覆盖原始对象下载、ffmpeg 转码与预览对象 PUT 的整体硬截止
   * @return {@code true} 表示本次生成；{@code false} 表示已存在或该媒体类型不支持预览
   */
  boolean ensurePreview(UUID blobId, String mediaType, ReadDeadline deadline);
}
