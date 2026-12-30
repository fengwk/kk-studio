import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { agentService } from '@/shared/api/agent-service'
import { ApiError } from '@/shared/api/client'
import { RemoteModelIdPicker } from '@/features/catalog/AiRemoteModelIdPicker'
import { setLocale } from '@/shared/i18n'

describe('RemoteModelIdPicker', () => {
  beforeEach(() => setLocale('en-US'))
  afterEach(() => vi.restoreAllMocks())

  it('fills the datalist with the provider model ids', async () => {
    const load = vi.spyOn(agentService, 'listRemoteModels').mockResolvedValue(['m-a', 'm-b'])
    const { container } = render(
      <RemoteModelIdPicker listId="ids" providerName="openai" />,
    )

    await userEvent.click(screen.getByRole('button', { name: 'Fetch models from Provider' }))

    expect(load).toHaveBeenCalledWith('openai')
    expect(await screen.findByRole('status')).toHaveTextContent('2 models found')
    const options = container.querySelectorAll('datalist#ids option')
    expect(Array.from(options).map((option) => option.getAttribute('value'))).toEqual(['m-a', 'm-b'])
  })

  it('uses the singular wording when the provider lists one model', async () => {
    // 英文计数文案按数量区分单复数，不出现「1 models」。
    vi.spyOn(agentService, 'listRemoteModels').mockResolvedValue(['m-a'])
    render(<RemoteModelIdPicker listId="ids" providerName="openai" />)

    await userEvent.click(screen.getByRole('button', { name: 'Fetch models from Provider' }))

    expect(await screen.findByRole('status')).toHaveTextContent('1 model found; pick it in Model ID.')
  })

  it('cannot fetch before a provider is chosen', () => {
    render(<RemoteModelIdPicker listId="ids" providerName="" />)
    expect(screen.getByRole('button', { name: 'Fetch models from Provider' })).toBeDisabled()
  })

  it('shows the upstream detail when the provider rejects the request', async () => {
    vi.spyOn(agentService, 'listRemoteModels').mockRejectedValue(
      new ApiError('The agent provider service request failed.', 502, 'upstream_failed',
        undefined, undefined, 'Provider model list returned HTTP 401'),
    )
    render(<RemoteModelIdPicker listId="ids" providerName="openai" />)

    await userEvent.click(screen.getByRole('button', { name: 'Fetch models from Provider' }))

    expect(await screen.findByRole('alert')).toHaveTextContent(
      'The agent provider service request failed. Provider model list returned HTTP 401',
    )
  })

  it.each(['result', 'failure'])('ignores a stale provider %s after switching', async (outcome) => {
    let settleOld!: () => void
    const old = new Promise<string[]>((resolve, reject) => {
      settleOld = outcome === 'result' ? () => resolve(['old-model']) : () => reject(new Error('old failure'))
    })
    vi.spyOn(agentService, 'listRemoteModels').mockReturnValueOnce(old).mockResolvedValueOnce(['current-model'])
    const { container, rerender } = render(<RemoteModelIdPicker listId="ids" providerName="a" />)
    const fetch = () => userEvent.click(screen.getByRole('button', { name: 'Fetch models from Provider' }))
    await fetch()

    rerender(<RemoteModelIdPicker listId="ids" providerName="b" />)
    await fetch()
    expect(await screen.findByRole('status')).toHaveTextContent('1 model found')
    await act(async () => settleOld())

    expect(container.querySelector('datalist option')).toHaveValue('current-model')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('drops results that belong to a previously selected provider', async () => {
    vi.spyOn(agentService, 'listRemoteModels').mockResolvedValue([])
    const { rerender } = render(<RemoteModelIdPicker listId="ids" providerName="a" />)
    await userEvent.click(screen.getByRole('button', { name: 'Fetch models from Provider' }))
    expect(await screen.findByRole('status')).toHaveTextContent('The Provider listed no models.')

    rerender(<RemoteModelIdPicker listId="ids" providerName="b" />)
    await waitFor(() => expect(screen.queryByRole('status')).not.toBeInTheDocument())
    rerender(<RemoteModelIdPicker listId="ids" providerName="a" />)
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
  })
})
