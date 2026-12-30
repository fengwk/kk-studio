import { useApplicationContributions } from '@/platform/extensions/ApplicationContributionsContext'

export function OverlayHost() {
  const { dialogs, overlays } = useApplicationContributions()
  return (
    <>
      {dialogs.map(({ id, component: Dialog }) => <Dialog key={id} />)}
      {overlays.map(({ id, component: Overlay }) => <Overlay key={id} />)}
    </>
  )
}
