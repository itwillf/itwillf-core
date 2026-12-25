// The JSON the server sends, with the Java field names (core's records, web's LiveMessages).
// Times are ISO-8601 text and percentages plain percent: 18 means +18%.

export const LEVELS = ['move', 'alert'] as const
export const DIRECTIONS = ['up', 'down', 'none'] as const

export type Level = (typeof LEVELS)[number]
export type Direction = (typeof DIRECTIONS)[number]

export interface Venue {
  exchange: string
  pair: string
  priceChangePct: number
  volumeMultiple: number | null
  url: string
}

export interface Market {
  medianChangePct: number | null
  btcChangePct: number | null
  ethChangePct: number | null
}

/** Java's Event record; not named Event, which the DOM already uses. */
export interface LiveEvent {
  id: string
  revision: number
  coin: string
  level: Level
  /** building, peaking, fading or over; shown as it comes, so a new one needs no new page. */
  phase: string
  direction: Direction
  headline: string
  startedAt: string
  detectedAt: string
  alertedAt: string | null
  updatedAt: string
  endedAt: string | null
  /** quiet, opposite_move, merged or data_lost. The page acts on merged only. */
  endReason: string | null
  priceChangePct: number
  peakPriceChangePct: number
  volumeMultiple: number | null
  windowSeconds: number
  buySharePct: number | null
  strength: number
  venues: Venue[]
  market: Market | null
  chartUrl: string
  listedAt: string | null
  dataInterrupted: boolean
}

export interface ExchangeStatus {
  exchange: string
  up: boolean
}

export interface ScannerStatus {
  heartbeatAt: string
  pairCount: number
  exchanges: ExchangeStatus[]
}

export interface Status {
  serverTime: string
  /** Null until the scanner's first heartbeat. */
  scanner: ScannerStatus | null
}

/** The body of GET /api/events. */
export interface EventsReply {
  revision: number
  reset: boolean
  events: LiveEvent[]
}

/** What arrives on /ws. */
export type ServerMessage =
  | { type: 'hello'; revision: number; status: Status }
  | { type: 'event'; event: LiveEvent }
  | { type: 'status'; status: Status }
