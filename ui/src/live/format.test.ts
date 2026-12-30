import { expect, test } from 'vitest'
import { ago, emptyText, headerText, marketText, multiple, percent, safeUrl } from './format'
import type { Status } from './types'

const now = Date.parse('2026-12-25T10:00:00Z')
const before = (seconds: number) => new Date(now - seconds * 1000).toISOString()

function status(heartbeatAge: number, down: string[] = []): Status {
  return {
    serverTime: before(0),
    scanner: {
      heartbeatAt: before(heartbeatAge),
      pairCount: 2914,
      exchanges: ['binance', 'bybit'].map((exchange) => ({ exchange, up: !down.includes(exchange) })),
    },
  }
}

test('percent', () => {
  expect(percent(18.04)).toBe('+18%')
  expect(percent(-4.12)).toBe('\u22124.1%')
  expect(percent(0.04)).toBe('0%')
  expect(percent(-0.04)).toBe('0%')
  expect(percent(9.96)).toBe('+10%')
})

test('multiple', () => {
  expect(multiple(12.4)).toBe('12×')
  expect(multiple(5.5)).toBe('5.5×')
  expect(multiple(6)).toBe('6×')
})

test('ago floors, in the largest unit that reads well', () => {
  expect(ago(before(-60), now)).toBe('0 s ago')
  expect(ago(before(59.9), now)).toBe('59 s ago')
  expect(ago(before(60), now)).toBe('1 min ago')
  expect(ago(before(3599), now)).toBe('59 min ago')
  expect(ago(before(3600), now)).toBe('1 h ago')
  expect(ago(before(48 * 3600 - 1), now)).toBe('47 h ago')
  expect(ago(before(48 * 3600), now)).toBe('2 days ago')
})

test('marketText', () => {
  const market = (medianChangePct: number | null, btcChangePct: number | null) =>
    marketText({ medianChangePct, btcChangePct, ethChangePct: null })
  expect(market(0.2, 0.3)).toBe('market flat (BTC +0.3%)')
  expect(market(-8, -6.1)).toBe('market \u22128% (BTC \u22126.1%)')
  expect(market(0.2, null)).toBe('market flat')
  expect(market(null, 2)).toBe('BTC +2%')
  expect(market(null, null)).toBeNull()
  expect(marketText(null)).toBeNull()
})

test('headerText', () => {
  expect(headerText(false, status(5), now)).toBe('Reconnecting')
  expect(headerText(true, status(5), now)).toBe('Live')
  expect(headerText(true, status(5, ['bybit']), now)).toBe('Live · Bybit is down')
  expect(headerText(true, status(5, ['binance', 'bybit']), now)).toBe('Live · Binance and Bybit are down')
  expect(headerText(true, status(180), now)).toBe('Scanner delayed, last update 3 min ago')
  expect(headerText(true, status(30), now)).toBe('Live')
  expect(headerText(true, status(31), now)).toBe('Scanner delayed, last update 31 s ago')
  expect(headerText(true, { serverTime: before(0), scanner: null }, now)).toBe('Scanner delayed')
  expect(headerText(true, null, now)).toBe('Scanner delayed')
})

test('emptyText says nothing is unusual while the scanner watches any exchange', () => {
  for (const down of [[], ['bybit'], ['binance']]) {
    expect(emptyText(true, status(5, down), now)).toBe('Nothing unusual right now')
  }
  for (const [connected, s] of [
    [false, status(5)],
    [true, status(31)],
    [true, status(5, ['binance', 'bybit'])],
    [true, { serverTime: before(0), scanner: null }],
    [true, null],
  ] as const) {
    expect(emptyText(connected, s, now)).toBe('Waiting for the scanner')
  }
})

test('safeUrl allows only https', () => {
  expect(safeUrl('https://x.test/a')).toBe('https://x.test/a')
  expect(safeUrl('javascript:alert(1)')).toBeUndefined()
  expect(safeUrl('http://x.test/a')).toBeUndefined()
  expect(safeUrl('/a')).toBeUndefined()
})
