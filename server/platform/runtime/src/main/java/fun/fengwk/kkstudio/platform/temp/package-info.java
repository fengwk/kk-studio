/**
 * 受管宿主临时上传：回执与归档元数据、临时文件发布与历史投影物化。
 *
 * <p>本包独占 {@code temp_upload} 与 {@code temp_upload_archive} 表；不引用 {@code platform.harness} 或 {@code
 * platform.orchestration}，两者按需引用本包。
 */
package fun.fengwk.kkstudio.platform.temp;
