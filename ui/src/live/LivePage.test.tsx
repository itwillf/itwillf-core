import { renderToStaticMarkup } from 'react-dom/server'
import { expect, test } from 'vitest'
import { LiveView, arrivalTracker } from './LivePage'
import { emptyState } from './state'
import type { LiveEvent } from './types'

const at = '2026-12-25T10:00:00Z'

const event = (id: string, level: LiveEvent['level'] = 'move'): LiveEvent => ({
  id, revision: 1, coin: id, level, phase: 'building', direction: 'up', headline: `Buying on ${id}`,
  startedAt: at, detectedAt: at, alertedAt: null, updatedAt: at, endedAt: null, endReason: null,
  priceChangePct: 18, peakPriceChangePct: 18, volumeMultiple: 12, windowSeconds: 300,
  buySharePct: 70, strength: 5, venues: [], market: null, chartUrl: 'https://x.test', listedAt: null,
  dataInterrupted: false,
})

const ids = (events: LiveEvent[]) => events.map((e) => e.id)

test('nothing in the first list is new or announced, nor is anything before it', () => {
  const track = arrivalTracker()
  expect(track([event('early', 'alert')], false)).toBeNull()
  expect(track([event('early', 'alert'), event('a', 'alert')], true)).toBeNull()
  expect(track([event('early', 'alert'), event('a', 'alert')], true)).toBeNull()
})

test('announces a new alert and a promoted move once', () => {
  const track = arrivalTracker()
  track([event('a')], true)

  const added = track([event('b', 'alert'), event('a')], true)!
  expect(ids(added.alerts)).toEqual(['b'])
  expect([...added.newRows]).toEqual(['b'])

  expect(track([event('b', 'alert'), event('a')], true)).toBeNull() // an update

  const promoted = track([event('b', 'alert'), event('a', 'alert')], true)!
  expect(ids(promoted.alerts)).toEqual(['a'])
  expect([...promoted.newRows]).toEqual(['b'])
})

test('a new move is a new row but not announced', () => {
  const track = arrivalTracker()
  track([], true)
  const added = track([event('a')], true)!
  expect(added.alerts).toEqual([])
  expect([...added.newRows]).toEqual(['a'])
})

test('an empty page shows the status, the empty text, the disclaimer and the source', () => {
  const html = renderToStaticMarkup(
    <LiveView
      state={{
        ...emptyState,
        status: {
          serverTime: at,
          scanner: {
            heartbeatAt: at,
            pairCount: 2914,
            exchanges: [{ exchange: 'binance', up: true }, { exchange: 'bybit', up: true }],
          },
        },
      }}
      connected
      serverNow={Date.parse(at)}
      newRows={new Set()}
      announced={[]}
    />,
  )
  for (const part of [
    'ItWillF',
    'Watching 2,914 pairs on Binance and Bybit',
    'Nothing unusual right now',
    'Describes unusual activity. Not financial advice.',
    'href="https://github.com/itwillf/itwillf-core"',
    'role="status"',
  ]) {
    expect(html).toContain(part)
  }
})
