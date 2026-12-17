import './feedback.css'

/**
 * 整页加载：占满视口，品牌标识外圈转动。区域内的加载使用 LoadingIndicator。
 * 减少动态效果时外圈与淡入都保持静态。
 */
export function PageLoading({ label }: { label: string }) {
  return (
    <div className="ui-page-loading" role="status" aria-busy="true">
      <span className="ui-page-loading-mark" aria-hidden="true">
        <img src={`${import.meta.env.BASE_URL}favicon.svg`} alt="" width={28} height={28} />
      </span>
      <span>{label}</span>
    </div>
  )
}
