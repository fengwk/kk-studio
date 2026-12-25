import { QueryClient, QueryObserver } from '@tanstack/react-query'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from './client'
import { dropDataOnRejection } from './query-rejection'

const key = ['assets', 'room']
let stop = () => {}
afterEach(() => stop())

/** 与页面相同：查询有观察者，先成功读取一次。 */
async function loaded() {
  const read = vi.fn<(signal: AbortSignal) => Promise<string[]>>().mockResolvedValue(['known'])
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const observer = new QueryObserver(client, { queryKey: key, queryFn: dropDataOnRejection(read) })
  stop = observer.subscribe(() => {})
  await vi.waitFor(() => expect(observer.getCurrentResult().data).toEqual(['known']))
  async function refetchFailing(failure: unknown) {
    read.mockRejectedValueOnce(failure)
    await client.refetchQueries({ queryKey: key })
    return client.getQueryState(key)
  }
  return { client, observer, read, refetchFailing }
}

describe('dropDataOnRejection', () => {
  it.each([400, 403, 404, 409, 410, 422])('drops loaded data when the server answers %i', async status => {
    const { refetchFailing } = await loaded()
    const failure = new ApiError('rejected', status)
    expect(await refetchFailing(failure)).toMatchObject({ status: 'error', data: undefined, error: failure })
  })

  it.each([
    ['network failure', new ApiError('offline', undefined, 'network_error')],
    ['timeout', new ApiError('Request timeout', undefined, 'timeout')],
    ['expired session', new ApiError('sign in', 401)],
    ['request timeout', new ApiError('slow', 408)],
    ['rate limit', new ApiError('busy', 429)],
    ['server failure', new ApiError('unavailable', 503)],
  ])('keeps loaded data after a temporary %s', async (_, failure) => {
    const { refetchFailing } = await loaded()
    expect(await refetchFailing(failure)).toMatchObject({ status: 'error', data: ['known'], error: failure })
  })

  it('restores dropped data only from the next successful read', async () => {
    const { client, observer, refetchFailing } = await loaded()
    await refetchFailing(new ApiError('forbidden', 403))
    expect(await refetchFailing(new ApiError('unavailable', 503))).toMatchObject({ status: 'error', data: undefined })
    await client.refetchQueries({ queryKey: key })
    expect(observer.getCurrentResult()).toMatchObject({ status: 'success', data: ['known'] })
  })

  it('ignores a rejection of a superseded read', async () => {
    const { client, observer, read } = await loaded()
    let reject!: (failure: Error) => void
    read.mockImplementationOnce(() => new Promise((_, fail) => { reject = fail }))
    const superseded = client.refetchQueries({ queryKey: key })
    await vi.waitFor(() => expect(read).toHaveBeenCalledTimes(2))
    const newer = client.refetchQueries({ queryKey: key })
    reject(new ApiError('forbidden', 403))
    await Promise.all([superseded, newer])
    expect(observer.getCurrentResult()).toMatchObject({ status: 'success', data: ['known'] })
    expect(read).toHaveBeenCalledTimes(3)
  })
})
