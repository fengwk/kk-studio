import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { RefreshCw } from 'lucide-react'
import type { EnvironmentDTO } from '@/shared/api/generated/contracts'
import { useI18n } from '@/shared/i18n'
import { Button } from '@/shared/ui/controls/Button'
import { Mono } from '@/shared/ui/data/Mono'
import { LoadingIndicator } from '@/shared/ui/feedback/LoadingSpinner'
import { StateBlock } from '@/shared/ui/feedback/StateBlock'
import { environmentResourceErrorText } from './environment-resource-utils'
import { environmentResourceQueryKeys, listInstalledSkills, syncInstalledSkills } from './local-resources'
import './environment-resources.css'

/** 机器上已安装技能的只读列表；同步只核对这些技能，不会新增安装。 */
export function EnvironmentSkillsSection({ environment }: { environment: EnvironmentDTO }) {
  const { t } = useI18n()
  const client = useQueryClient()
  const offline = environment.status === 'OFFLINE'
  const queryKey = environmentResourceQueryKeys.installedSkills(environment.id)
  const skills = useQuery({
    queryKey,
    queryFn: ({ signal }) => listInstalledSkills(environment.id, signal),
    enabled: !offline,
  })
  const sync = useMutation({
    mutationFn: async () => {
      await client.cancelQueries({ queryKey })
      return syncInstalledSkills(environment.id)
    },
    onSuccess: installed => client.setQueryData(queryKey, installed),
    // 失败的同步也可能已经替换或清理了部分技能。
    onError: () => client.invalidateQueries({ queryKey }),
  })
  const title = t('ai.environment.skills.title')

  return <section className="env-mgmt-section" aria-label={title}>
    <div className="env-mgmt-section-header">
      <h3 className="env-mgmt-section-title">{title}</h3>
      <Button size="compact" variant="secondary" disabled={offline} loading={sync.isPending} onClick={() => sync.mutate()}>
        <RefreshCw aria-hidden="true" />{t('ai.environment.skills.sync')}
      </Button>
    </div>
    {sync.isError && <p className="env-resource-error" role="alert">
      {environmentResourceErrorText(sync.error, t, 'ai.environment.skills.syncFailed')}
    </p>}
    {offline
      ? <StateBlock title={t('ai.environment.skills.offline')} />
      : skills.isPending
        ? <LoadingIndicator label={t('ai.environment.skills.loading')} />
        : skills.isError
          ? <StateBlock tone="danger" title={t('ai.environment.skills.loadFailed')}
            action={<Button size="compact" variant="secondary" onClick={() => void skills.refetch()}>{t('shared.retry')}</Button>} />
          : skills.data.length === 0
            ? <StateBlock title={t('ai.environment.skills.empty')} />
            : <ul className="env-skill-list" aria-label={title}>
              {skills.data.map(skill => <li key={skill.id}>
                <span>{skill.name}</span>
                <Mono className="env-skill-digest" title={skill.sha256}>{skill.sha256.slice(0, 12)}</Mono>
              </li>)}
            </ul>}
  </section>
}
