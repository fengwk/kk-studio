import { useI18n } from '@/shared/i18n'
import { Mono } from '@/shared/ui/data/Mono'
import { displayedEnvironmentCapabilities, environmentCapabilityState } from '@/features/environment/environment-capabilities'
import {
  environmentCapabilityLabel,
  environmentCapabilityNameLabel,
  environmentCapabilityStateLabel,
} from '@/shared/i18n/catalogs/environmentCapabilities'
import { formatTimestamp } from '@/features/environment/environment-utils'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import './environment-management.css'

export interface EnvironmentHostSectionProps {
  environment: EnvironmentDTO
}

export function EnvironmentHostSection({ environment }: EnvironmentHostSectionProps) {
  const { t, locale } = useI18n()
  const lastSeen = formatTimestamp(environment.lastSeenAt)
  const capabilities = displayedEnvironmentCapabilities(environment).map((name) => ({
    name,
    state: environmentCapabilityState(environment, name),
  }))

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
          <span className="val env-host-capabilities" aria-label={environmentCapabilityLabel('environment.capability.list', locale)}>
            {capabilities.map(({ name, state }) => (
              <span key={name} className={`env-host-capability is-${state}`}>
                <span>{environmentCapabilityNameLabel(name, locale)}</span>
                <span>{environmentCapabilityStateLabel(state, locale)}</span>
              </span>
            ))}
          </span>
        </div>
      </div>
    </section>
  )
}
