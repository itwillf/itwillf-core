import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { LiveConnection } from './connection'
import { visibleEvents, type LiveState } from './state'
import type { EventsReply, LiveEvent, Status } from './types'

beforeEach(() => vi.useFakeTimers({ now: Date.parse('2026-12-25T10:00:00Z') }))
afterEach(() => vi.useRealTimers())

class FakeSocket {
  onmessage: ((e: { data: unknown }) => void) | null = null
  onclose: (() => void) | null = null
  onerror: (() => void) | null = null
  closed = false
  close() {
    this.closed = true
  }
  receive(message: unknown) {
    this.onmessage?.({ data: typeof message === 'string' ? message : JSON.stringify(message) })
  }
}

interface Fetch {
  query: string
  resolve(reply: unknown): void
  reject(error: Error): void
}

function setUp(random = 1) {
  const sockets: FakeSocket[] = []
  const fetches: Fetch[] = []
  const seen = { state: null as LiveState | null, connected: false }
  const connection = new LiveConnection(
    {
      openSocket: () => {
        const socket = new FakeSocket()
        sockets.push(socket)
        return socket as unknown as WebSocket
      },
      fetchEvents: (query) =>
        new Promise<EventsReply>((resolve, reject) => {
          fetches.push({ query, resolve: resolve as (reply: unknown) => void, reject })
        }),
      random: () => random,
    },
    (state, connected) => Object.assign(seen, { state, connected }),
  )
  connection.start()
  const socket = () => sockets[sockets.length - 1]
  const answer = async (reply: unknown) => {
    fetches[fetches.length - 1].resolve(reply)
    await vi.advanceTimersByTimeAsync(0)
  }
  const ids = () => (seen.state ? visibleEvents(seen.state).map((e) => e.id) : [])
  return { connection, sockets, fetches, seen, socket, answer, ids }
}

function event(id: string, revision: number, more: Partial<LiveEvent> = {}): LiveEvent {
  const at = '2026-12-25T09:59:00Z'
  return {
    id, revision, coin: id.toUpperCase(), level: 'move', phase: 'building', direction: 'up',
    headline: `Unusual buying on ${id}`, startedAt: at, detectedAt: at, alertedAt: null,
    updatedAt: at, endedAt: null, endReason: null, priceChangePct: 18, peakPriceChangePct: 18,
    volumeMultiple: 12, windowSeconds: 300, buySharePct: 70, strength: 5,
    venues: [{ exchange: 'binance', pair: 'AUSDT', priceChangePct: 18, volumeMultiple: null, url: 'https://x.test' }],
    market: { medianChangePct: 0.1, btcChangePct: null, ethChangePct: null },
    chartUrl: 'https://x.test/chart', listedAt: null, dataInterrupted: false, ...more,
  }
}

const status: Status = {
  serverTime: '2026-12-25T10:05:00Z',
  scanner: { heartbeatAt: '2026-12-25T10:04:59Z', pairCount: 2914, exchanges: [{ exchange: 'bybit', up: true }] },
}
const hello = (revision: number) => ({ type: 'hello', revision, status })
const push = (e: unknown) => ({ type: 'event', event: e })
const reply = (revision: number, events: unknown[], reset = false) => ({ revision, reset, events })

test('fetches only after hello, and applies held messages after the list', async () => {
  const t = setUp()
  t.socket().receive(push(event('early', 11)))
  t.socket().receive({ type: 'status', status })
  expect(t.fetches).toHaveLength(0)
  expect(t.seen.state?.revision).toBe(0)

  t.socket().receive(hello(10))
  expect(t.fetches.map((f) => f.query)).toEqual(['limit=50'])
  expect(t.seen.state?.clockOffsetMs).toBe(300_000)
  t.socket().receive(push(event('during', 12)))
  t.socket().receive(push(event('listed', 9, { phase: 'fading' })))
  expect(t.ids()).toEqual([])
  expect(t.seen.state?.revision).toBe(0)

  await t.answer(reply(10, [event('listed', 10)]))

  expect(t.ids()).toEqual(['during', 'early', 'listed'])
  expect(t.seen.state?.revision).toBe(12)
  expect(visibleEvents(t.seen.state!)[2].phase).toBe('building')

  t.socket().receive(push(event('after', 13)))
  expect(t.ids()).toContain('after')
})

test('is connected only once the list is applied', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  expect(t.seen.connected).toBe(false)

  await t.answer(reply(3, []))
  expect(t.seen.connected).toBe(true)

  t.socket().onclose?.()
  expect(t.seen.connected).toBe(false)
})

test('reconnects with sinceRevision set to the last applied revision', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  await t.answer(reply(3, [event('a', 3)]))
  t.socket().receive(push(event('b', 7)))

  t.socket().onclose?.()
  await vi.advanceTimersByTimeAsync(2000)
  t.socket().receive(push(event('c', 20)))
  t.socket().receive(hello(20))

  expect(t.fetches[1].query).toBe('sinceRevision=7')
})

/** Waits with nothing but sockets that stay silent, then greets the page on the next good one. */
async function greetAfter(t: ReturnType<typeof setUp>, ms: number, revision: number) {
  await vi.advanceTimersByTimeAsync(ms)
  while (t.socket().closed) {
    await vi.advanceTimersByTimeAsync(1000)
  }
  t.socket().receive(hello(revision))
}

test('aLongSleepReloadsTheList', async () => {
  const t = setUp()
  t.socket().receive(hello(90))
  await t.answer(reply(90, [event('kept', 80), event('lost', 90)]))
  t.socket().onclose?.()

  // The database was restored meanwhile, and its revision has since passed the page's.
  await greetAfter(t, 5 * 60_000 + 1, 95)
  expect(t.fetches.map((f) => f.query)).toEqual(['limit=50', 'limit=50'])
  expect(t.ids()).toEqual(['kept', 'lost']) // until the new list is there
  await t.answer(reply(95, [event('kept', 80), event('new', 95)]))

  expect(t.ids()).toEqual(['kept', 'new'])
  expect(t.seen.connected).toBe(true)
})

test('a shorter one only asks for what changed', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  await t.answer(reply(3, [event('a', 3)]))
  t.socket().onclose?.()

  await greetAfter(t, 4 * 60_000, 4)
  expect(t.fetches[1].query).toBe('sinceRevision=3')
  await t.answer(reply(4, [event('b', 4)]))

  expect(t.ids()).toEqual(['a', 'b'])
})

test('a long time without a break is no sleep', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  await t.answer(reply(3, [event('a', 3)]))
  for (let i = 0; i < 60; i++) {
    await vi.advanceTimersByTimeAsync(10_000)
    t.socket().receive({ type: 'status', status })
  }
  t.socket().onclose?.()

  await greetAfter(t, 0, 3)
  expect(t.fetches[1].query).toBe('sinceRevision=3')
})

test('a computer that slept reloads the list, whatever the old socket still delivers', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  await t.answer(reply(3, [event('lost', 3)]))

  vi.setSystemTime(Date.now() + 3_600_000) // timers do not run in a sleep
  t.socket().receive({ type: 'status', status })
  expect(t.seen.connected).toBe(false)
  await greetAfter(t, 0, 4)
  expect(t.fetches[1].query).toBe('limit=50')
  await t.answer(reply(4, [event('new', 4)]))

  expect(t.ids()).toEqual(['new'])
})

test('events that arrive during a reload count only above the revision of its list', async () => {
  const t = setUp()
  t.socket().receive(hello(90))
  await t.answer(reply(90, [event('kept', 80)]))
  t.socket().onclose?.()
  await greetAfter(t, 5 * 60_000 + 1, 95)
  expect(t.fetches[1].query).toBe('limit=50')

  t.socket().receive(push(event('below', 96)))
  t.socket().receive(push(event('kept', 97, { phase: 'fading' })))
  t.socket().receive(push(event('above', 99)))
  // Without the first one, which was merged away by then.
  await t.answer(reply(98, [event('kept', 98, { phase: 'over' })]))
  expect(t.fetches[2].query).toBe('sinceRevision=98')
  await t.answer(reply(98, []))

  expect(t.ids()).toEqual(['above', 'kept'])
  expect(visibleEvents(t.seen.state!)[1].phase).toBe('over')
  expect(t.seen.state?.revision).toBe(99)
})

test('a list that was asked for before a sleep is as old as the sleep', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  vi.setSystemTime(Date.now() + 3_600_000) // timers do not run in a sleep
  await t.answer(reply(3, [event('lost', 3)]))

  t.socket().receive({ type: 'status', status })
  expect(t.seen.connected).toBe(false)
  await greetAfter(t, 0, 4)

  expect(t.fetches[1].query).toBe('limit=50')
})

test('a reload that did not finish is done again', async () => {
  const t = setUp()
  t.socket().receive(hello(90))
  await t.answer(reply(90, [event('lost', 90)]))
  t.socket().onclose?.()
  await greetAfter(t, 6 * 60_000, 95)
  t.fetches[1].reject(new Error('503'))

  await greetAfter(t, 0, 95)

  expect(t.fetches[2].query).toBe('limit=50')
})

test('keeps asking for limit=50 until a list has been applied', async () => {
  const t = setUp()
  t.socket().receive(push(event('a', 7)))
  t.socket().receive(hello(7))
  t.fetches[0].reject(new Error('503'))
  await vi.advanceTimersByTimeAsync(2000)
  t.socket().receive(hello(7))

  expect(t.fetches[1].query).toBe('limit=50')
})

test('a list older than the hello is caught up before the page is connected', async () => {
  // The list can come from a web machine that is behind the one holding the socket.
  const t = setUp()
  t.socket().receive(hello(10))
  await t.answer(reply(9, [event('a', 9)]))
  expect(t.fetches[1].query).toBe('sinceRevision=9')
  expect(t.seen.connected).toBe(false)

  await t.answer(reply(10, [event('b', 10)]))

  expect(t.seen.connected).toBe(true)
  expect(t.ids()).toEqual(['a', 'b'])
})

test('a reset reply after a restored database replaces the list', async () => {
  const t = setUp()
  t.socket().receive(hello(90))
  await t.answer(reply(90, [event('lost', 90)]))
  t.socket().onclose?.()
  await vi.advanceTimersByTimeAsync(2000)

  t.socket().receive(hello(12))
  await t.answer(reply(12, [event('kept', 11)], true))

  expect(t.ids()).toEqual(['kept'])
  expect(t.seen.state?.revision).toBe(12)
  expect(t.fetches).toHaveLength(2)
})

test('a failed fetch closes the socket and retries', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  t.fetches[0].reject(new Error('429'))
  await vi.advanceTimersByTimeAsync(0)
  expect(t.sockets[0].closed).toBe(true)

  await vi.advanceTimersByTimeAsync(2000)
  expect(t.sockets).toHaveLength(2)
})

test.each([
  ['not an object', 'nonsense'],
  ['no events', { revision: 3, reset: false }],
  ['no revision', { reset: false, events: [] }],
])('a reply with %s is a failed fetch', async (_, bad) => {
  const t = setUp()
  t.socket().receive(hello(3))
  await t.answer(bad)

  expect(t.sockets[0].closed).toBe(true)
  expect(t.seen.connected).toBe(false)
})

test('a fetch that hangs is given up after 10 s, and its late answer is ignored', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  await vi.advanceTimersByTimeAsync(9999)
  t.socket().receive({ type: 'status', status })
  expect(t.sockets[0].closed).toBe(false)

  await vi.advanceTimersByTimeAsync(1)
  expect(t.sockets[0].closed).toBe(true)

  await t.answer(reply(3, [event('late', 3)]))
  expect(t.ids()).toEqual([])
  expect(t.seen.connected).toBe(false)
})

test.each([
  [0, 0.5],
  [1, 1],
])('waits 0.5 to 1 times min(30 s, 1 s doubled per failure), and starts over after a success (random %d)', async (random, factor) => {
  const t = setUp(random)
  const failAndExpectRetryAfter = async (ms: number) => {
    const before = t.sockets.length
    t.socket().onclose?.()
    await vi.advanceTimersByTimeAsync(ms - 1)
    expect(t.sockets).toHaveLength(before)
    await vi.advanceTimersByTimeAsync(1)
    expect(t.sockets).toHaveLength(before + 1)
  }
  for (const seconds of [2, 4, 8, 16, 30, 30]) {
    await failAndExpectRetryAfter(seconds * 1000 * factor)
  }

  t.socket().receive(hello(1))
  await t.answer(reply(1, []))

  await failAndExpectRetryAfter(2000 * factor)
})

test('a hello alone is not a success', async () => {
  const t = setUp()
  t.socket().onclose?.()
  await vi.advanceTimersByTimeAsync(2000)
  t.socket().receive(hello(1))
  t.socket().onclose?.()

  await vi.advanceTimersByTimeAsync(3999)
  expect(t.sockets).toHaveLength(2)
})

test('a socket error and the close that follows count as one failure', async () => {
  const t = setUp()
  const { onerror, onclose } = t.socket()
  onerror?.()
  onclose?.()

  await vi.advanceTimersByTimeAsync(2000)
  expect(t.sockets).toHaveLength(2)
})

test('reconnects after 30 s without any message', async () => {
  const t = setUp()
  t.socket().receive(hello(1))
  await t.answer(reply(1, []))
  await vi.advanceTimersByTimeAsync(20_000)
  t.socket().receive({ type: 'status', status })

  await vi.advanceTimersByTimeAsync(29_999)
  expect(t.sockets[0].closed).toBe(false)
  await vi.advanceTimersByTimeAsync(1)
  expect(t.sockets[0].closed).toBe(true)
  expect(t.seen.connected).toBe(false)
  await vi.advanceTimersByTimeAsync(2000)
  expect(t.sockets).toHaveLength(2)
})

test('gives up on a socket that never sends anything', async () => {
  const t = setUp()
  await vi.advanceTimersByTimeAsync(32_000)

  expect(t.sockets).toHaveLength(2)
})

test('stop() ends timers and closes the socket', async () => {
  const t = setUp()
  t.socket().receive(hello(1))

  t.connection.stop()

  expect(t.sockets[0].closed).toBe(true)
  expect(vi.getTimerCount()).toBe(0)
  await t.answer(reply(1, [event('a', 1)]))
  expect(t.ids()).toEqual([])
  expect(t.sockets).toHaveLength(1)
})

test('stop() cancels a pending reconnect', () => {
  const t = setUp()
  t.socket().onclose?.()

  t.connection.stop()

  expect(vi.getTimerCount()).toBe(0)
})

test('messages from a replaced socket are ignored', async () => {
  const t = setUp()
  const old = t.socket()
  const { onmessage, onclose } = old
  old.receive(hello(1))
  await t.answer(reply(1, []))
  onclose?.()
  await vi.advanceTimersByTimeAsync(2000)

  onmessage?.({ data: JSON.stringify(push(event('stale', 5))) })
  onclose?.()

  expect(t.ids()).toEqual([])
  expect(t.socket().closed).toBe(false)
  await vi.advanceTimersByTimeAsync(2000)
  expect(t.sockets).toHaveLength(2)
})

test('ignores messages it does not understand', async () => {
  const t = setUp()
  t.socket().receive(hello(1))
  await t.answer(reply(1, []))

  for (const bad of [
    'not json',
    'null',
    '7',
    { type: 'news' },
    { type: 'event' },
    { type: 'status' },
    { type: 'status', status: { serverTime: 'soon', scanner: null } },
    { type: 'status', status: { ...status, scanner: { heartbeatAt: status.serverTime } } },
    push(null),
    push(event('a', 2, { startedAt: 'yesterday' })),
    push(event('a', 2, { venues: [null] as never })),
    push({ ...event('a', 2), headline: undefined }),
    push({ ...event('a', 2), revision: '2' }),
  ]) {
    t.socket().receive(bad)
  }

  expect(t.ids()).toEqual([])
  expect(t.seen.state?.revision).toBe(1)
  expect(t.seen.connected).toBe(true)
  expect(t.sockets[0].closed).toBe(false)
  t.socket().receive(push(event('good', 2, { endReason: 'opposite_move', market: null })))
  expect(t.ids()).toEqual(['good'])
})

test('leaves out of a reply only the events it does not understand', async () => {
  const t = setUp()
  t.socket().receive(hello(3))

  await t.answer(reply(3, [event('a', 2), event('b', 3, { startedAt: 'yesterday' })]))

  expect(t.ids()).toEqual(['a'])
  expect(t.seen.connected).toBe(true)
})

test('a late answer for a replaced socket does not lift the limit on the new fetch', async () => {
  const t = setUp()
  t.socket().receive(hello(3))
  t.socket().onclose?.()
  await vi.advanceTimersByTimeAsync(2000)
  t.socket().receive(hello(3))

  t.fetches[0].resolve(reply(3, []))
  await vi.advanceTimersByTimeAsync(10_000)

  expect(t.sockets[1].closed).toBe(true)
})

test('a follow-up list still behind the hello is a failed fetch', async () => {
  // A web machine that cannot read its database answers with what it has.
  const t = setUp()
  t.socket().receive(hello(10))
  await t.answer(reply(9, [event('a', 9)]))
  await t.answer(reply(9, []))

  expect(t.seen.connected).toBe(false)
  expect(t.sockets[0].closed).toBe(true)

  await vi.advanceTimersByTimeAsync(2000)
  t.socket().receive(hello(10))
  expect(t.fetches[2].query).toBe('sinceRevision=9')
  await t.answer(reply(10, [event('b', 10)]))
  expect(t.seen.connected).toBe(true)
  expect(t.ids()).toEqual(['a', 'b'])
})

test('a first list from before a database restore is replaced by the follow-up', async () => {
  const t = setUp()
  t.socket().receive(hello(12))
  await t.answer(reply(90, [event('lost', 90)]))
  expect(t.fetches[1]?.query).toBe('sinceRevision=90')
  expect(t.seen.connected).toBe(false)

  await t.answer(reply(12, [event('kept', 11)], true))
  t.socket().receive(push(event('next', 13)))

  expect(t.seen.connected).toBe(true)
  expect(t.ids()).toEqual(['kept', 'next'])
})

test('a list properly ahead of the hello costs one extra request', async () => {
  // An event was published between the hello and the fetch.
  const t = setUp()
  t.socket().receive(hello(10))
  await t.answer(reply(11, [event('a', 11)]))
  await t.answer(reply(11, []))

  expect(t.fetches.map((f) => f.query)).toEqual(['limit=50', 'sinceRevision=11'])
  expect(t.seen.connected).toBe(true)
  expect(t.sockets[0].closed).toBe(false)
})

const without = (e: object, key: string) => Object.fromEntries(Object.entries(e).filter(([k]) => k !== key))

const good = event('a', 2)
const venue = good.venues[0]
const market = good.market!
const nullable = ['alertedAt', 'endedAt', 'endReason', 'volumeMultiple', 'buySharePct', 'market', 'listedAt']
const nullableNested = ['venue.volumeMultiple', 'market.medianChangePct', 'market.btcChangePct', 'market.ethChangePct']

/** Every declared field in turn: absent, wrongly typed, and null where the type does not allow it. */
const broken: [string, unknown][] = [
  ...Object.keys(good).flatMap((key): [string, unknown][] => [
    ...(nullable.includes(key) ? [] : [[`no ${key}`, without(good, key)] as [string, unknown]]),
    // {} is a market with every field missing, which reads as all null.
    [`wrong ${key}`, { ...good, [key]: key === 'market' ? [] : {} }],
    ...(nullable.includes(key) ? [] : [[`null ${key}`, { ...good, [key]: null }] as [string, unknown]]),
  ]),
  ...Object.keys(venue).flatMap((key): [string, unknown][] => {
    const inVenue = (v: unknown) => ({ ...good, venues: [v] })
    return [
      ...(nullableNested.includes(`venue.${key}`)
        ? []
        : [[`no venue.${key}`, inVenue(without(venue, key))] as [string, unknown]]),
      [`wrong venue.${key}`, inVenue({ ...venue, [key]: {} })],
      ...(nullableNested.includes(`venue.${key}`)
        ? []
        : [[`null venue.${key}`, inVenue({ ...venue, [key]: null })] as [string, unknown]]),
    ]
  }),
  ...Object.keys(market).flatMap((key): [string, unknown][] => [
    [`wrong market.${key}`, { ...good, market: { ...market, [key]: '1' } }],
  ]),
]

test.each(broken)('leaves out an event with %s', async (_, bad) => {
  const t = setUp()
  t.socket().receive(hello(1))
  await t.answer(reply(1, []))

  t.socket().receive(push(bad))

  expect(t.ids()).toEqual([])
})

test('accepts null where the types allow it, and fields it does not know', async () => {
  const t = setUp()
  t.socket().receive(hello(1))
  await t.answer(reply(1, []))
  const nulls = Object.fromEntries(nullable.map((key) => [key, null]))

  t.socket().receive(push({ ...good, ...nulls, id: 'nulls', newer: 1 }))
  t.socket().receive(
    push({
      ...good,
      id: 'nested',
      revision: 3,
      venues: [{ ...venue, volumeMultiple: null, newer: 1 }],
      market: { medianChangePct: null, btcChangePct: null, ethChangePct: null, newer: 1 },
    }),
  )

  expect(t.ids()).toEqual(['nested', 'nulls'])
})

test('reads a missing nullable field as null', async () => {
  const t = setUp()
  t.socket().receive(hello(1))
  await t.answer(reply(1, []))
  const bare = Object.fromEntries(Object.entries(good).filter(([key]) => !nullable.includes(key)))

  t.socket().receive(push({ ...bare, id: 'bare' }))
  t.socket().receive(push({ ...good, id: 'nested', revision: 3, venues: [without(venue, 'volumeMultiple')], market: {} }))

  const [missing, nested] = visibleEvents(t.seen.state!)
  expect(missing).toMatchObject(Object.fromEntries(nullable.map((key) => [key, null])))
  expect(nested.venues[0].volumeMultiple).toBeNull()
  expect(nested.market).toEqual({ medianChangePct: null, btcChangePct: null, ethChangePct: null })
})

test('keeps an event with values of a newer server', async () => {
  const t = setUp()
  t.socket().receive(hello(1))
  const newer = { level: 'siren', phase: 'exploding', direction: 'sideways', endReason: 'bored' }

  await t.answer(reply(1, [{ ...good, ...newer, id: 'listed', revision: 1 }]))
  t.socket().receive(push({ ...good, ...newer, id: 'pushed' }))

  expect(t.ids()).toEqual(['listed', 'pushed'])
  for (const e of visibleEvents(t.seen.state!)) {
    expect(e).toMatchObject({ level: 'move', phase: 'exploding', direction: 'none', endReason: 'bored' })
  }
})

test('a reset list behind the hello is a failed fetch', async () => {
  const t = setUp()
  t.socket().receive(hello(100))
  await t.answer(reply(90, [event('a', 90)], true))

  expect(t.fetches).toHaveLength(1)
  expect(t.seen.connected).toBe(false)
  expect(t.sockets[0].closed).toBe(true)
  await vi.advanceTimersByTimeAsync(2000)
  expect(t.sockets).toHaveLength(2)
})

test('converges after a database restore that the socket machine has not yet noticed', async () => {
  const t = setUp()
  t.socket().receive(hello(100))
  await t.answer(reply(100, [event('lost', 100)]))
  t.socket().onclose?.()
  await vi.advanceTimersByTimeAsync(2000)
  t.socket().receive(hello(100))
  await t.answer(reply(90, [event('kept', 89)], true))
  expect(t.seen.connected).toBe(false)

  await vi.advanceTimersByTimeAsync(4000)
  t.socket().receive(hello(90))
  expect(t.fetches[2].query).toBe('sinceRevision=90')
  await t.answer(reply(90, []))

  expect(t.seen.connected).toBe(true)
  expect(t.ids()).toEqual(['kept'])
})
