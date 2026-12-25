import { applyEvent, applyReply, applyStatus, emptyState, type LiveState } from './state'
import {
  DIRECTIONS,
  END_REASONS,
  LEVELS,
  PHASES,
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

/**
 * Keeps the page's state current: opens the socket, fetches the list once greeted, applies the
 * events that arrived meanwhile, and starts over with a growing random delay when anything fails.
 */
export class LiveConnection {
  private readonly deps: Deps
  private readonly onChange: (state: LiveState, connected: boolean) => void

  private state = emptyState
  private listApplied = false // ever, on any socket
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

  private async load(socket: WebSocket, helloRevision: number): Promise<void> {
    try {
      let reply = await this.fetchList()
      if (socket !== this.socket) {
        return
      }
      let state = applyReply(this.state, reply)
      this.listApplied = true
      // The list may come from a web machine behind the one holding the socket, which will not
      // send what that one had already passed. Ask once for the rest.
      if (!reply.reset && state.revision < helloRevision) {
        this.state = state
        reply = await this.fetchList()
        if (socket !== this.socket) {
          return
        }
        state = applyReply(this.state, reply)
      }
      this.state = this.held.reduce(applyEvent, state)
      this.held = []
      this.synced = true
      this.failures = 0
      this.changed()
    } catch {
      if (socket === this.socket) {
        this.fail()
      }
    }
  }

  private async fetchList(): Promise<EventsReply> {
    const query = this.listApplied ? `sinceRevision=${this.state.revision}` : 'limit=50'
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
// know; that is left out rather than allowed to break the page.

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
  if (type === 'event' && isEvent(event)) {
    return { type, event }
  }
  return null
}

function parseReply(reply: unknown): EventsReply {
  if (!isObject(reply) || !isNumber(reply.revision) || !Array.isArray(reply.events)) {
    throw new Error('Not a list of events')
  }
  return { revision: reply.revision, reset: reply.reset === true, events: reply.events.filter(isEvent) }
}

function isEvent(e: unknown): e is LiveEvent {
  return (
    isObject(e) &&
    isString(e.id) &&
    isNumber(e.revision) &&
    isString(e.coin) &&
    isOneOf(LEVELS, e.level) &&
    isOneOf(PHASES, e.phase) &&
    isOneOf(DIRECTIONS, e.direction) &&
    (e.endReason == null || isOneOf(END_REASONS, e.endReason)) &&
    isString(e.headline) &&
    isTime(e.startedAt) &&
    isNumber(e.priceChangePct) &&
    isString(e.chartUrl) &&
    Array.isArray(e.venues) &&
    e.venues.every((v) => isObject(v) && isString(v.exchange) && isString(v.url)) &&
    (e.market == null || isObject(e.market))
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
      scanner.exchanges.every((x) => isObject(x) && isString(x.exchange) && typeof x.up === 'boolean'))
  )
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}

function isString(value: unknown): value is string {
  return typeof value === 'string'
}

function isNumber(value: unknown): value is number {
  return Number.isFinite(value)
}

function isTime(value: unknown): boolean {
  return isString(value) && !Number.isNaN(Date.parse(value))
}

function isOneOf(values: readonly string[], value: unknown): boolean {
  return isString(value) && values.includes(value)
}
