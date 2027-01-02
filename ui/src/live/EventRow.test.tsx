import { renderToStaticMarkup } from 'react-dom/server'
import { expect, test } from 'vitest'
import { EventRow } from './EventRow'
import type { LiveEvent } from './types'

const now = Date.parse('2026-12-25T10:00:00Z')
const startedAt = '2026-12-25T09:56:00Z'

const event: LiveEvent = {
  id: 'a', revision: 1, coin: 'XYZ', level: 'move', phase: 'building', direction: 'up',
  headline: 'Unusual buying on XYZ', startedAt, detectedAt: startedAt, alertedAt: null,
  updatedAt: startedAt, endedAt: null, endReason: null, priceChangePct: 18, peakPriceChangePct: 18,
  volumeMultiple: 12, windowSeconds: 300, buySharePct: 70, strength: 5,
  venues: [
    { exchange: 'binance', pair: 'XYZUSDT', priceChangePct: 18, volumeMultiple: 12, url: 'https://b.test/XYZ' },
    { exchange: 'bybit', pair: 'XYZUSDT', priceChangePct: 18, volumeMultiple: 12, url: 'https://y.test/XYZ' },
  ],
  market: { medianChangePct: 0.1, btcChangePct: 0.3, ethChangePct: 0.2 },
  chartUrl: 'https://c.test/XYZ', listedAt: null, dataInterrupted: false,
}

const render = (more: Partial<LiveEvent> = {}) =>
  renderToStaticMarkup(<EventRow event={{ ...event, ...more }} serverNow={now} />)

/** What a visitor reads: the markup without its tags. */
const text = (html: string) => html.replace(/<[^>]*>/g, ' ').replace(/\s+/g, ' ')

test('shows headline, change, volume, exchanges, market, start and links', () => {
  const html = render()
  for (const part of [
    'Unusual buying on XYZ',
    'building',
    '+18% · volume 12× usual',
    'Binance, Bybit · market flat (BTC +0.3%)',
    'started 4 min ago',
  ]) {
    expect(text(html)).toContain(part)
  }
  for (const url of ['https://c.test/XYZ', 'https://b.test/XYZ', 'https://y.test/XYZ']) {
    expect(html).toContain(`href="${url}"`)
  }
  expect(text(html)).not.toContain('ALERT')
})

test('an alert carries the visible word ALERT', () => {
  expect(text(render({ level: 'alert' }))).toContain('ALERT')
})

test('a volume-only event shows no price change', () => {
  const html = text(render({ direction: 'none', market: null }))
  expect(html).toContain('volume 12× usual')
  expect(html).not.toContain('%')
})

test.each([
  ['up', '🔺 Sharp rise on XYZ', 18, 'rising', '▲', '+18%'],
  ['down', '🔻 Sharp drop on XYZ', -4.1, 'falling', '▼', '−4.1%'],
] as const)('a move %s has its own colour and arrow', (direction, headline, priceChangePct, colour, arrow, shown) => {
  const html = render({ direction, headline, priceChangePct })
  expect(html).toContain(`<span class="arrow ${colour}" aria-hidden="true">${arrow}</span>${headline.slice(3)}`)
  expect(html).toContain(`<span class="${colour}">${shown}</span>`)
  expect(html).not.toMatch(/🔺|🔻/u)
})

test('a rise that has turned into a loss shows the loss in red', () => {
  expect(render({ direction: 'up', priceChangePct: -2 })).toContain('<span class="falling">−2%</span>')
})

test('volume alone is neither green nor red', () => {
  expect(render({ direction: 'none', headline: '🔹 Unusual volume on XYZ' })).not.toMatch(/rising|falling/)
})

test('leaves out volume when it is null', () => {
  const html = text(render({ volumeMultiple: null }))
  expect(html).toContain('+18%')
  expect(html).not.toContain('volume')
})

test('a new listing says "New listing · trading for 12 min"', () => {
  expect(text(render({ listedAt: '2026-12-25T09:48:00Z' }))).toContain('New listing · trading for 12 min')
  expect(text(render())).not.toContain('New listing')
})

test('interrupted data shows "data interrupted" instead of the phase', () => {
  const html = text(render({ dataInterrupted: true }))
  expect(html).toContain('data interrupted')
  expect(html).not.toContain('building')
})

test.each(['<img src=x>', '币安人生'])('a coin named %s is shown as plain text', (coin) => {
  const html = render({ coin, headline: `Unusual buying on ${coin}` })
  expect(html).not.toContain('<img')
  expect(html).toContain(coin.replace('<', '&lt;').replace('>', '&gt;'))
})

test('a link that is not https is left out, keeping the exchange name', () => {
  const html = render({
    chartUrl: 'javascript:alert(1)',
    venues: [{ ...event.venues[0], url: 'http://b.test/XYZ' }],
  })
  expect(html).not.toContain('href')
  expect(text(html)).toContain('Binance')
  expect(text(html)).not.toContain('Chart')
})

test('two pairs on one exchange are told apart in the link text and label', () => {
  const [binance, bybit] = event.venues
  const html = render({
    venues: [binance, { ...binance, pair: 'XYZUSDC' }, { ...binance, pair: '1000XYZTRY' }, bybit],
  })
  for (const name of ['Binance XYZ/USDT', 'Binance XYZ/USDC', 'Binance 1000XYZTRY']) {
    expect(html).toContain(`aria-label="${name}, XYZ"`)
    expect(html).toContain(`>${name}</a>`)
  }
  expect(html).toContain('aria-label="Bybit, XYZ"')
  expect(html).toContain('>Bybit</a>')
})

test('only the name of its own exchange is taken off a coin', () => {
  const bybit = event.venues[1]
  const html = render({ coin: 'XYZ (Binance)', venues: [bybit, { ...bybit, pair: 'XYZUSDC' }] })
  expect(html).toContain('>Bybit XYZUSDC</a>')
})

test('pairs of a coin that is named after its exchange are read without that name', () => {
  const bybit = event.venues[1]
  const html = render({ coin: 'XYZ (Bybit)', venues: [bybit, { ...bybit, pair: 'XYZUSDC' }] })
  for (const name of ['Bybit XYZ/USDT', 'Bybit XYZ/USDC']) {
    expect(html).toContain(`aria-label="${name}, XYZ (Bybit)"`)
    expect(html).toContain(`>${name}</a>`)
  }
})
