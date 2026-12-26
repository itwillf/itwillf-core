import { expect, test } from 'vitest'
import { applyEvent, applyReply, applyStatus, emptyState, visibleEvents, type LiveState } from './state'
import type { EventsReply, LiveEvent } from './types'

const start = (minute: number) => new Date(Date.UTC(2026, 11, 25, 10, minute)).toISOString()

function event(id: string, revision: number, more: Partial<LiveEvent> = {}): LiveEvent {
  return {
    id, revision, coin: id.toUpperCase(), level: 'move', phase: 'building', direction: 'up',
    headline: `Unusual buying on ${id}`, startedAt: start(0), detectedAt: start(0), alertedAt: null,
    updatedAt: start(0), endedAt: null, endReason: null, priceChangePct: 18, peakPriceChangePct: 18,
    volumeMultiple: 12, windowSeconds: 300, buySharePct: 70, strength: 5, venues: [], market: null,
    chartUrl: 'https://x.test/chart', listedAt: null, dataInterrupted: false, ...more,
  }
}

const merged = (id: string, revision: number, more: Partial<LiveEvent> = {}) =>
  event(id, revision, { phase: 'over', endReason: 'merged', ...more })

const reply = (revision: number, events: LiveEvent[], reset = false): EventsReply => ({ revision, reset, events })

const ids = (s: LiveState) => visibleEvents(s).map((e) => e.id)

const apply = (events: LiveEvent[], s: LiveState = emptyState) => events.reduce(applyEvent, s)

test('a higher revision replaces, a lower one is ignored', () => {
  let s = apply([event('a', 5, { phase: 'building' })])
  s = applyEvent(s, event('a', 7, { phase: 'peaking' }))
  s = applyEvent(s, event('a', 6, { phase: 'fading' }))

  expect(visibleEvents(s)[0].phase).toBe('peaking')
  expect(s.revision).toBe(7)
})

test('visible events are newest start first and an update does not reorder them', () => {
  let s = apply([event('old', 1, { startedAt: start(1) }), event('new', 2, { startedAt: start(2) })])
  s = applyEvent(s, event('old', 3, { startedAt: start(1), phase: 'peaking' }))

  expect(ids(s)).toEqual(['new', 'old'])
})

test('start times are compared as times, not as text', () => {
  const s = apply([
    event('whole', 1, { startedAt: '2026-12-25T10:00:00Z' }),
    event('later', 2, { startedAt: '2026-12-25T10:00:00.500Z' }),
  ])

  expect(ids(s)).toEqual(['later', 'whole'])
})

test('events with equal start times keep a stable order', () => {
  const one = apply([event('a', 1), event('b', 2)])
  const other = apply([event('b', 2), event('a', 3)])

  expect(ids(one)).toEqual(['a', 'b'])
  expect(ids(other)).toEqual(['a', 'b'])
})

test('a merged event disappears and an older message does not bring it back', () => {
  let s = apply([event('a', 1), merged('a', 3)])
  s = applyEvent(s, event('a', 2))

  expect(ids(s)).toEqual([])
})

test('an event merged before the list was read is not brought back by an older message', () => {
  // The latest list leaves merged events out, so there is no marker for this one.
  let s = applyReply(emptyState, reply(10, [event('kept', 4)]))
  s = applyEvent(s, event('gone', 8))

  expect(ids(s)).toEqual(['kept'])
})

test('a reply merges, the higher revision winning, and takes the higher revision', () => {
  let s = applyReply(emptyState, reply(5, [event('a', 4), event('b', 5)]))
  s = applyEvent(s, event('a', 9, { phase: 'peaking' }))
  s = applyReply(s, reply(8, [event('a', 7), merged('b', 8), event('c', 6)]))

  expect(ids(s)).toEqual(['a', 'c'])
  expect(visibleEvents(s)[0].phase).toBe('peaking')
  expect(s.revision).toBe(9)
})

test('a reset reply replaces everything, including a higher revision', () => {
  let s = apply([event('a', 90), event('b', 91)])
  s = applyReply(s, reply(12, [event('a', 11, { phase: 'fading' })], true))

  expect(ids(s)).toEqual(['a'])
  expect(visibleEvents(s)[0].phase).toBe('fading')
  expect(s.revision).toBe(12)

  s = applyEvent(s, event('c', 13))
  expect(ids(s)).toEqual(['a', 'c'])
})

test('keeps the 50 newest events', () => {
  let s = emptyState
  for (let i = 0; i < 60; i++) {
    s = applyEvent(s, event(`e${i}`, i + 1, { startedAt: start(i) }))
  }

  expect(ids(s)).toHaveLength(50)
  expect(ids(s)[0]).toBe('e59')
  expect(ids(s)[49]).toBe('e10')
  expect(s.events.size).toBe(50)
})

test('days of merged events leave the map bounded, and none of them comes back', () => {
  let s = applyReply(emptyState, reply(1, []))
  for (let i = 0; i < 5000; i++) {
    s = applyEvent(s, event(`e${i}`, 2 * i + 2))
    s = applyEvent(s, merged(`e${i}`, 2 * i + 3))
  }

  expect(s.events.size).toBeLessThanOrEqual(250)
  for (const i of [0, 1, 2500, 4999]) {
    s = applyEvent(s, event(`e${i}`, 2 * i + 2))
  }
  expect(ids(s)).toEqual([])
})

test('clock offset comes from serverTime', () => {
  const browserNow = Date.parse('2026-12-25T09:55:00Z')
  const status = { serverTime: '2026-12-25T10:00:00Z', scanner: null }

  const s = applyStatus(emptyState, status, browserNow)

  expect(s.clockOffsetMs).toBe(300_000)
  expect(s.status).toEqual(status)
})

test('dropping a row newer than the reply does not turn later updates into old news', () => {
  // The server reads the revision and the events separately, so a reply can hold newer ones.
  const rows = Array.from({ length: 49 }, (_, i) => event(`e${i}`, i + 1, { startedAt: start(i + 2) }))
  let s = applyReply(emptyState, reply(100, [event('oldest', 110, { startedAt: start(0) }), ...rows]))
  s = applyEvent(s, event('new', 105, { startedAt: start(59) }))
  expect(ids(s)).not.toContain('oldest')

  s = applyEvent(s, event('e0', 107, { startedAt: start(2), phase: 'peaking' }))

  expect(visibleEvents(s).find((e) => e.id === 'e0')?.phase).toBe('peaking')
})
