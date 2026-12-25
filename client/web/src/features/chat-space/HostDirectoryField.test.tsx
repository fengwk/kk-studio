import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import * as chatSpaceApi from './chat-space-api'
import { HostDirectoryField } from './HostDirectoryField'

afterEach(() => vi.restoreAllMocks())

function Harness() {
  const [value, setValue] = useState('')
  return <>
    <HostDirectoryField id="dir" label="Directory" spaceId="space" environmentId="env" value={value} onChange={setValue} />
    <output data-testid="value">{value}</output>
  </>
}

describe('HostDirectoryField', () => {
  it('keeps the confirmed directory when a background listing refetch fails', async () => {
    const browse = vi.spyOn(chatSpaceApi, 'browseHostDirectories').mockResolvedValue({
      path: '/srv',
      parent: '/',
      roots: ['/'],
      directories: ['app'],
      hasMore: false,
    })
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    render(<QueryClientProvider client={client}><Harness /></QueryClientProvider>)
    fireEvent.change(screen.getByRole('combobox', { name: 'Directory' }), { target: { value: '/srv/' } })
    await waitFor(() => expect(screen.getByTestId('value')).toHaveTextContent('/srv'))

    browse.mockRejectedValue(new Error('offline'))
    const key = ['space-host-directories', 'space', 'env', '/srv']
    await act(async () => {
      await client.refetchQueries({ queryKey: key })
    })
    await waitFor(() => expect(client.getQueryCache().find({ queryKey: key })?.state.status).toBe('error'))
    await screen.findByRole('alert')
    expect(client.getQueryCache().find({ queryKey: key })?.state.data).not.toBeUndefined()
    expect(screen.getByTestId('value')).toHaveTextContent('/srv')
  })
})
