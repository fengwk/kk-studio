import { useContext, useEffect, useRef, useState } from 'react'
import { fetchSessionResource } from '@/shared/api/resource-service'
import { useI18n } from '@/shared/i18n'
import { LoadingSpinner } from '@/shared/ui/feedback/LoadingSpinner'
import { ResourceSessionContext } from '@/shared/ui/markdown/ResourceUriContext'

const FILE_RESOURCE_URI = /^resource:\/\/files\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/

/** A private resource URI is never handed to the browser as a navigable URL. */
export function ResourceUri({ uri, label, image = false }: {
  uri: string
  label?: string
  image?: boolean
}) {
  const sessionId = useContext(ResourceSessionContext)
  const { t } = useI18n()
  const match = FILE_RESOURCE_URI.exec(uri)
  const resourceId = match?.[1]
  if (resourceId == null || !sessionId) {
    return <span className="md-resource-unavailable">{label ?? uri} — {t('ai.resource.unavailable')}</span>
  }
  return image
    ? <ResourceImage key={`${sessionId}:${resourceId}`} sessionId={sessionId} resourceId={resourceId} label={label ?? t('ai.resource.image')} />
    : <ResourceLink
        key={`${sessionId}:${resourceId}`}
        sessionId={sessionId}
        resourceId={resourceId}
        label={label ?? uri}
      />
}

function ResourceImage({ sessionId, resourceId, label }: { sessionId: string; resourceId: string; label: string }) {
  const { t } = useI18n()
  const [src, setSrc] = useState<string | null>(null)
  const [failed, setFailed] = useState(false)
  useEffect(() => {
    let active = true
    let objectUrl: string | null = null
    const controller = new AbortController()
    void fetchSessionResource(sessionId, resourceId, false, controller.signal).then((blob) => {
      if (active) {
        objectUrl = URL.createObjectURL(blob)
        setSrc(objectUrl)
      }
    }).catch(() => {
      if (active) setFailed(true)
    })
    return () => {
      active = false
      controller.abort()
      if (objectUrl != null) URL.revokeObjectURL(objectUrl)
    }
  }, [sessionId, resourceId])
  if (failed) return <span role="status">{t('ai.resource.previewFailed')}</span>
  return src == null
    ? <LoadingSpinner label={t('ai.resource.loading')} />
    : <img src={src} alt={label} />
}

function ResourceLink({ sessionId, resourceId, label }: {
  sessionId: string
  resourceId: string
  label: string
}) {
  const { t } = useI18n()
  const [preview, setPreview] = useState<Blob | null>(null)
  const [error, setError] = useState(false)
  const [busy, setBusy] = useState(false)
  const filename = label.replace(/[\\/:*?"<>|]/g, '_') || 'resource'

  const request = useRef<AbortController | null>(null)
  useEffect(() => () => {
    if (request.current) {
      request.current.abort()
      request.current = null
      setBusy(false)
    }
  }, [])

  async function load(download: boolean) {
    if (request.current) return
    const controller = new AbortController()
    request.current = controller
    setBusy(true)
    setError(false)
    if (!download) setPreview(null)
    try {
      const blob = await fetchSessionResource(sessionId, resourceId, download, controller.signal)
      if (controller.signal.aborted) return
      if (!download) {
        setPreview(blob)
        return
      }
      const url = URL.createObjectURL(blob)
      try {
        const anchor = document.createElement('a')
        anchor.href = url
        anchor.download = filename
        anchor.click()
      } finally {
        window.setTimeout(() => URL.revokeObjectURL(url), 0)
      }
    } catch {
      if (!controller.signal.aborted) setError(true)
    } finally {
      if (request.current === controller) request.current = null
      if (!controller.signal.aborted) setBusy(false)
    }
  }

  return (
    <span className="md-resource-link">
      <span>{label}</span>{' '}
      <button type="button" onClick={() => void load(false)} disabled={busy}>{t('ai.resource.preview')}</button>{' '}
      <button type="button" onClick={() => void load(true)} disabled={busy}>{t('ai.resource.download')}</button>
      {busy ? <LoadingSpinner label={t('ai.resource.loading')} /> : null}
      {error ? <span role="alert">{t('ai.resource.previewFailed')}</span> : null}
      {preview != null ? <ResourcePreview blob={preview} label={label} /> : null}
    </span>
  )
}

function ResourcePreview({ blob, label }: { blob: Blob; label: string }) {
  const { t } = useI18n()
  const [text, setText] = useState<string | null>(null)
  const [imageUrl, setImageUrl] = useState<string | null>(null)
  const [failed, setFailed] = useState(false)
  const isImage = blob.type.startsWith('image/')
  const isText = blob.type.startsWith('text/') || blob.type.includes('json') || blob.type.includes('xml')
  useEffect(() => {
    let active = true
    let objectUrl: string | null = null
    if (isImage) {
      try {
        objectUrl = URL.createObjectURL(blob)
        setImageUrl(objectUrl)
      } catch {
        setFailed(true)
      }
    } else if (isText) {
      void blob.text().then((value) => {
        if (active) setText(value)
      }).catch(() => {
        if (active) setFailed(true)
      })
    }
    return () => {
      active = false
      if (objectUrl != null) URL.revokeObjectURL(objectUrl)
    }
  }, [blob, isImage, isText])
  if (failed) return <span role="status">{t('ai.resource.previewFailed')}</span>
  if (isImage) {
    return imageUrl == null
      ? <LoadingSpinner label={t('ai.resource.loading')} />
      : <img src={imageUrl} alt={label} />
  }
  if (isText) return text == null
    ? <LoadingSpinner label={t('ai.resource.loading')} />
    : <span className="md-resource-text-preview">{text}</span>
  return <span role="status">{t('ai.resource.previewUnsupported')}</span>
}
