import type { Resource } from '@/features/canvas/domain'
import { useCanvasResourceUrl } from '@/features/canvas/useCanvasResourceUrl'
import { isFiniteNumber } from '@/shared/lib/value'

export function CanvasResourceThumbnail({ resource }: { resource: Resource }) {
  const dimensions = resourceDimensions(resource)
  const {
    targetRef,
    url,
  } = useCanvasResourceUrl({
    canvasId: resource.canvasId,
    blobId: resource.blobId,
    kind: 'preview',
    lazy: true,
    enabled: (resource.kind === 'IMAGE' || resource.kind === 'VIDEO') && Boolean(resource.blobId),
  })
  return (
    <span className="canvas-resource-thumbnail" ref={targetRef} data-kind={resource.kind}>
      {url ? (
        <img
          src={url}
          alt=""
          width={dimensions?.width}
          height={dimensions?.height}
          draggable={false}
          loading="lazy"
          decoding="async"
        />
      ) : (
        <span aria-hidden="true">{resourceIcon(resource.kind)}</span>
      )}
    </span>
  )
}

function resourceIcon(kind: Resource['kind']): string {
  if (kind === 'IMAGE') {
    return '▧'
  }
  if (kind === 'VIDEO') {
    return '▶'
  }
  if (kind === 'AUDIO') {
    return '♪'
  }
  return 'T'
}

function resourceDimensions(resource: Resource): { width: number; height: number } | null {
  const { width, height } = resource
  return isFiniteNumber(width) && width > 0 && isFiniteNumber(height) && height > 0
    ? { width, height }
    : null
}
