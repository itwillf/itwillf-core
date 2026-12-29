import { applyEvent, applyReply, applyStatus, emptyState, type LiveState } from './state'
import {
  DIRECTIONS,
  LEVELS,
  type EventsReply,
  type LiveEvent,
  type ServerMessage,
  type Status,
} from './types'

export interface Deps {
  openSocket(): WebSocket
  /** GET /api/events?{query}. Rejects unless the answer is a successful one. */
  fetchEvents(query: string): Promise<EventsReply>
  random(): number
}

/** The server sends a status every 10 s. */
const SILENCE_LIMIT_MS = 30_000
const FETCH_LIMIT_MS = 10_000
const RETRY_BASE_MS = 1_000
const RETRY_CAP_MS = 30_000
/** After this long without the server, the list is fetched anew instead of what has changed. */
const RELOAD_AFTER_MS = 5 * 60_000

/**
 * Keeps the page's state current: opens the socket, fetches the list once greeted, applies the
 * events that arrived meanwhile, and starts over with a growing random delay when anything fails.
 */
export class LiveConnection {
  private readonly deps: Deps
  private readonly onChange: (state: LiveState, connected: boolean) => void

  private state = emptyState
  private currentAt = -Infinity // when the state was last known to be current; by the clock, which runs on in a sleep
  private failures = 0 // since a list was last applied

  // The current socket's; all reset when it is dropped.
  private socket: WebSocket | null = null
  private greeted = false
  private synced = false // the list is applied, so events apply as they come
  private held: LiveEvent[] = []
  private silenceTimer: ReturnType<typeof setTimeout> | undefined
  private fetchTimer: ReturnType<typeof setTimeout> | undefined

  private retryTimer: ReturnType<typeof setTimeout> | undefined

  constructor(deps: Deps, onChange: (state: LiveState, connected: boolean) => void) {
    this.deps = deps
    this.onChange = onChange
  }

  start(): void {
    this.connect()
  }

  stop(): void {
    clearTimeout(this.retryTimer)
    this.drop()
  }

  private connect(): void {
    const socket = this.deps.openSocket()
    this.socket = socket
    socket.onmessage = (e: MessageEvent) => {
      if (socket === this.socket) {
        this.receive(socket, e.data)
      }
    }
    socket.onclose = socket.onerror = () => {
      if (socket === this.socket) {
        this.fail()
      }
    }
    this.expectMessage()
  }

  private expectMessage(): void {
    clearTimeout(this.silenceTimer)
    this.silenceTimer = setTimeout(() => this.fail(), SILENCE_LIMIT_MS)
  }

  private drop(): void {
    const socket = this.socket
    this.socket = null
    this.greeted = false
    this.synced = false
    this.held = []
    clearTimeout(this.silenceTimer)
    clearTimeout(this.fetchTimer)
    socket?.close()
  }

  private fail(): void {
    this.drop()
    this.failures++
    const delay = Math.min(RETRY_CAP_MS, RETRY_BASE_MS * 2 ** this.failures)
    // Random, so that the pages a restart disconnects do not all come back at once.
    this.retryTimer = setTimeout(() => this.connect(), (0.5 + 0.5 * this.deps.random()) * delay)
    this.changed()
  }

  private receive(socket: WebSocket, data: unknown): void {
    if (this.synced) {
      if (this.isOutdated()) {
        // The computer slept. The server has given this socket up, and what it still delivers is old.
        this.fail()
        return
      }
      this.currentAt = Date.now()
    }
    this.expectMessage()
    const message = parseMessage(data)
    switch (message?.type) {
      case 'hello':
        if (message.status) {
          this.apply(applyStatus(this.state, message.status, Date.now()))
        }
        if (!this.greeted) {
          this.greeted = true
          void this.load(socket, message.revision)
        }
        break
      case 'status':
        this.apply(applyStatus(this.state, message.status, Date.now()))
        break
      case 'event':
        if (this.synced) {
          this.apply(applyEvent(this.state, message.event))
        } else {
          this.held.push(message.event)
        }
    }
  }

  private isOutdated(): boolean {
    return Date.now() - this.currentAt > RELOAD_AFTER_MS
  }

  private async load(socket: WebSocket, helloRevision: number): Promise<void> {
    try {
      const anew = this.isOutdated()
      // Before the fetch, because the computer may sleep while it waits for the answer.
      const askedAt = Date.now()
      let reply = await this.fetchList(anew ? 'limit=50' : this.changes())
      if (socket !== this.socket) {
        return
      }
      // A list fetched anew replaces the rows: after a long time the database may have been
      // restored and its revision have passed the page's again, which no reply would tell.
      let state = applyReply(this.state, anew ? { ...reply, reset: true } : reply)
      if (anew) {
        this.currentAt = askedAt
      }
      // The list may come from a web machine other than the one holding the socket. One that is
      // behind leaves a gap the socket will not fill; one that has not yet noticed a restored
      // database is ahead of it. Ask once more.
      if (!reply.reset && reply.revision !== helloRevision) {
        this.state = state
        reply = await this.fetchList(this.changes())
        if (socket !== this.socket) {
          return
        }
        state = applyReply(this.state, reply)
      }
      // The page may properly be ahead of the hello, but behind it there is still a gap, even
      // after a reset: that list too can come from a machine that is behind.
      if (state.revision < helloRevision) {
        this.state = state
        throw new Error('The list is behind the socket')
      }
      this.state = this.held.reduce(applyEvent, state)
      this.held = []
      this.synced = true
      this.currentAt = askedAt
      this.failures = 0
      this.changed()
    } catch {
      if (socket === this.socket) {
        this.fail()
      }
    }
  }

  private changes(): string {
    return `sinceRevision=${this.state.revision}`
  }

  private async fetchList(query: string): Promise<EventsReply> {
    let timer: ReturnType<typeof setTimeout> | undefined
    const tooSlow = new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error('The list took too long')), FETCH_LIMIT_MS)
      this.fetchTimer = timer // for drop()
    })
    try {
      return parseReply(await Promise.race([this.deps.fetchEvents(query), tooSlow]))
    } finally {
      clearTimeout(timer) // not fetchTimer, which by now may be a newer fetch's
    }
  }

  private apply(state: LiveState): void {
    if (state !== this.state) {
      this.state = state
      this.changed()
    }
  }

  private changed(): void {
    this.onChange(this.state, this.synced)
  }
}

// What follows checks what the server sent. A newer server may send what this page does not
// know; that must neither break the page nor hide an event.

/** Null for a message to ignore. A hello counts even if its status or revision does not. */
function parseMessage(data: unknown): ServerMessage | { type: 'hello'; revision: number; status: null } | null {
  let message: unknown
  try {
    message = JSON.parse(String(data))
  } catch {
    return null
  }
  if (!isObject(message)) {
    return null
  }
  const { type, revision, status, event } = message
  if (type === 'hello') {
    return { type, revision: isNumber(revision) ? revision : 0, status: isStatus(status) ? status : null }
  }
  if (type === 'status' && isStatus(status)) {
    return { type, status }
  }
  if (type === 'event') {
    const parsed = parseEvent(event)
    return parsed && { type, event: parsed }
  }
  return null
}

function parseReply(reply: unknown): EventsReply {
  if (!isObject(reply) || !isNumber(reply.revision) || !Array.isArray(reply.events)) {
    throw new Error('Not a list of events')
  }
  const events = reply.events.map(parseEvent).filter((e) => e !== null)
  return { revision: reply.revision, reset: reply.reset === true, events }
}

/** The fields that may be null. One that is missing is read as null. */
const NULLABLE = ['alertedAt', 'endedAt', 'endReason', 'volumeMultiple', 'buySharePct', 'market', 'listedAt']
const NULLABLE_IN_VENUE = ['volumeMultiple']
const NULLABLE_IN_MARKET = ['medianChangePct', 'btcChangePct', 'ethChangePct']

/** Null for what is not an event. An unknown level reads as move, an unknown direction as none. */
function parseEvent(received: unknown): LiveEvent | null {
  if (!isObject(received)) {
    return null
  }
  const filled = withNulls(NULLABLE, received) as Record<string, unknown>
  const { venues, market } = filled
  const e = {
    ...filled,
    venues: Array.isArray(venues) ? venues.map((v) => withNulls(NULLABLE_IN_VENUE, v)) : venues,
    market: withNulls(NULLABLE_IN_MARKET, market),
  }
  if (!isEvent(e)) {
    return null
  }
  return {
    ...e,
    level: LEVELS.find((level) => level === e.level) ?? 'move',
    direction: DIRECTIONS.find((direction) => direction === e.direction) ?? 'none',
  }
}

/** An object with null for each of the keys it lacks; anything else as it is. */
function withNulls(keys: string[], value: unknown): unknown {
  return isObject(value) ? { ...Object.fromEntries(keys.map((key) => [key, null])), ...value } : value
}

type ReceivedEvent = Omit<LiveEvent, 'level' | 'direction'> & { level: string; direction: string }

/** Every field of LiveEvent: the page renders them, and a wrong type there would blank it. */
function isEvent(e: unknown): e is ReceivedEvent {
  return (
    isObject(e) &&
    isString(e.id) &&
    isNumber(e.revision) &&
    isString(e.coin) &&
    isString(e.level) &&
    isString(e.phase) &&
    isString(e.direction) &&
    isString(e.headline) &&
    isTime(e.startedAt) &&
    isTime(e.detectedAt) &&
    orNull(isTime, e.alertedAt) &&
    isTime(e.updatedAt) &&
    orNull(isTime, e.endedAt) &&
    orNull(isString, e.endReason) &&
    isNumber(e.priceChangePct) &&
    isNumber(e.peakPriceChangePct) &&
    orNull(isNumber, e.volumeMultiple) &&
    isNumber(e.windowSeconds) &&
    orNull(isNumber, e.buySharePct) &&
    isNumber(e.strength) &&
    Array.isArray(e.venues) &&
    e.venues.every(isVenue) &&
    orNull(isMarket, e.market) &&
    isString(e.chartUrl) &&
    orNull(isTime, e.listedAt) &&
    isBoolean(e.dataInterrupted)
  )
}

function isVenue(v: unknown): boolean {
  return (
    isObject(v) &&
    isString(v.exchange) &&
    isString(v.pair) &&
    isNumber(v.priceChangePct) &&
    orNull(isNumber, v.volumeMultiple) &&
    isString(v.url)
  )
}

function isMarket(m: unknown): boolean {
  return (
    isObject(m) &&
    orNull(isNumber, m.medianChangePct) &&
    orNull(isNumber, m.btcChangePct) &&
    orNull(isNumber, m.ethChangePct)
  )
}

function isStatus(s: unknown): s is Status {
  if (!isObject(s) || !isTime(s.serverTime)) {
    return false
  }
  const scanner = s.scanner
  return (
    scanner === null ||
    (isObject(scanner) &&
      isTime(scanner.heartbeatAt) &&
      isNumber(scanner.pairCount) &&
      Array.isArray(scanner.exchanges) &&
      scanner.exchanges.every((x) => isObject(x) && isString(x.exchange) && isBoolean(x.up)))
  )
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function isString(value: unknown): value is string {
  return typeof value === 'string'
}

function isBoolean(value: unknown): value is boolean {
  return typeof value === 'boolean'
}

function isNumber(value: unknown): value is number {
  return Number.isFinite(value)
}

function isTime(value: unknown): boolean {
  return isString(value) && !Number.isNaN(Date.parse(value))
}

/** Null, or what the check accepts. */
function orNull(check: (value: unknown) => boolean, value: unknown): boolean {
  return value === null || check(value)
}
