import { useI18n } from '@/shared/i18n'
import { Mono } from '@/shared/ui/data/Mono'
import { formatTimestamp } from '@/features/environment/environment-utils'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import './environment-management.css'

export interface EnvironmentHostSectionProps {
  environment: EnvironmentDTO
}

export function EnvironmentHostSection({ environment }: EnvironmentHostSectionProps) {
  const { t } = useI18n()
  const lastSeen = formatTimestamp(environment.lastSeenAt)
  const capabilityIds = (environment.capabilities ?? []).map(({ name }) => name).filter(Boolean)

  return (
    <section className="env-mgmt-section" aria-label={t('ai.environment.runtime.title')}>
      <div className="env-mgmt-section-header">
        <h3 className="env-mgmt-section-title">{t('ai.environment.runtime.title')}</h3>
      </div>

      <div className="env-host-grid">
        <div className="env-host-meta-card">
          <span className="lbl">UUID</span>
          <Mono className="val">{environment.id}</Mono>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.lastDaemonVersion')}</span>
          <Mono className="val">{environment.daemonVersion ?? '—'}</Mono>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.runtime.operatingSystem')}</span>
          <span className="val">{environment.operatingSystem ?? '—'}</span>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.runtime.timeZone')}</span>
          <span className="val">{environment.timeZone ?? '—'}</span>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.runtime.userName')}</span>
          <Mono className="val">{environment.userName ?? '—'}</Mono>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.runtime.homeDirectory')}</span>
          <Mono className="val">{environment.homeDirectory ?? '—'}</Mono>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.lastSeen')}</span>
          <span className="val">{lastSeen || '—'}</span>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.runtime.note')}</span>
          <span className="val">{environment.note ?? '—'}</span>
        </div>
        <div className="env-host-meta-card">
          <span className="lbl">{t('ai.environment.capabilities')}</span>
          {/* 能力键是完整标识符：整体不折断，超出宽度时在键之间换行。 */}
          <span className="val env-host-capabilities">
            {capabilityIds.length > 0
              ? capabilityIds.map((id) => (
                  <span key={id} className="env-host-capability">
                    {id}
                  </span>
                ))
              : '—'}
          </span>
        </div>
      </div>
    </section>
  )
}
