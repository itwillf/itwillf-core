import type { Market, Status } from './types'

/** A heartbeat older than this means the scanner is delayed. */
const DELAYED_AFTER_MS = 30_000

/** One decimal below 10, none from there on. */
function short(v: number): number {
  return Math.abs(v) < 10 ? Number(v.toFixed(1)) : Math.round(v)
}

export function percent(v: number): string {
  const n = short(v)
  const sign = n > 0 ? '+' : n < 0 ? '\u2212' : ''
  return `${sign}${Math.abs(n)}%`
}

export function multiple(v: number): string {
  return `${short(v)}×`
}

/** The time from `iso` to `serverNow`, rounded down; never negative. */
export function since(iso: string, serverNow: number): string {
  const seconds = Math.max(0, Math.floor((serverNow - Date.parse(iso)) / 1000))
  if (seconds < 60) return `${seconds} s`
  if (seconds < 3600) return `${Math.floor(seconds / 60)} min`
  if (seconds < 48 * 3600) return `${Math.floor(seconds / 3600)} h`
  return `${Math.floor(seconds / 86_400)} days`
}

export function ago(iso: string, serverNow: number): string {
  return `${since(iso, serverNow)} ago`
}

export function marketText(m: Market | null): string | null {
  if (!m) return null
  const median = m.medianChangePct
  const btc = m.btcChangePct == null ? null : `BTC ${percent(m.btcChangePct)}`
  if (median == null) return btc
  const market = Math.abs(median) < 0.5 ? 'market flat' : `market ${percent(median)}`
  return btc ? `${market} (${btc})` : market
}

export function exchangeName(id: string): string {
  return id.charAt(0).toUpperCase() + id.slice(1)
}

export function exchangeList(ids: string[]): string {
  const names = ids.map(exchangeName)
  return names.length < 2 ? names.join('') : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`
}

function delayed(heartbeatAt: string, serverNow: number): boolean {
  return serverNow - Date.parse(heartbeatAt) > DELAYED_AFTER_MS
}

function downExchanges(s: Status): string[] {
  return s.scanner?.exchanges.filter((x) => !x.up).map((x) => x.exchange) ?? []
}

function allDown(s: Status): boolean {
  const down = downExchanges(s).length
  return down > 0 && down === s.scanner?.exchanges.length
}

export function headerText(connected: boolean, s: Status | null, serverNow: number): string {
  if (!connected) return 'Reconnecting'
  if (!s?.scanner) return 'Scanner delayed'
  if (delayed(s.scanner.heartbeatAt, serverNow)) {
    return `Scanner delayed, last update ${ago(s.scanner.heartbeatAt, serverNow)}`
  }
  const down = downExchanges(s)
  if (down.length === 0) return 'Live'
  return `Live · ${exchangeList(down)} ${down.length === 1 ? 'is' : 'are'} down`
}

export function emptyText(connected: boolean, s: Status | null, serverNow: number): string {
  const watching = connected && !!s?.scanner && !delayed(s.scanner.heartbeatAt, serverNow) && !allDown(s)
  return watching ? 'Nothing unusual right now' : 'Waiting for the scanner'
}

/** The address if it is safe to link to (https), else undefined. */
export function safeUrl(url: string): string | undefined {
  try {
    return new URL(url).protocol === 'https:' ? url : undefined
  } catch {
    return undefined
  }
}
