import { expect, test, type APIRequestContext, type Page, type WebSocketRoute } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import type { LiveEvent, ScannerStatus } from '../src/live/types'

// The database and the scanner status are shared: each test posts the status it needs
// and uses a coin name of its own.

/** A move that started just now, up 18% on 12x volume. */
function event(coin: string, changes: Partial<LiveEvent> = {}): LiveEvent {
  const now = new Date().toISOString()
  const url = `https://www.binance.com/en/trade/${coin}_USDT`
  return {
    id: randomUUID(),
    revision: 0,
    coin,
    level: 'move',
    phase: 'building',
    direction: 'up',
    headline: `\u{1F53A} Unusual buying on ${coin}`,
    startedAt: now,
    detectedAt: now,
    alertedAt: null,
    updatedAt: now,
    endedAt: null,
    endReason: null,
    priceChangePct: 18,
    peakPriceChangePct: 18,
    volumeMultiple: 12,
    windowSeconds: 300,
    buySharePct: 70,
    strength: 5,
    venues: [{ exchange: 'binance', pair: `${coin}USDT`, priceChangePct: 18, volumeMultiple: 12, url }],
    market: { medianChangePct: 0.1, btcChangePct: 0.3, ethChangePct: 0.2 },
    chartUrl: url,
    listedAt: null,
    dataInterrupted: false,
    ...changes,
  }
}

async function publish(request: APIRequestContext, e: LiveEvent) {
  await expect(await request.post('/test/events', { data: e })).toBeOK()
}

async function heartbeat(request: APIRequestContext, ageMs = 0) {
  const status: ScannerStatus = {
    heartbeatAt: new Date(Date.now() - ageMs).toISOString(),
    pairCount: 2914,
    exchanges: [
      { exchange: 'binance', up: true },
      { exchange: 'bybit', up: true },
    ],
  }
  await expect(await request.post('/test/status', { data: status })).toBeOK()
}

const header = (page: Page) => page.locator('header .status')
const row = (page: Page, coin: string) => page.getByRole('listitem').filter({ hasText: coin })

/** Survives only as long as the page is not loaded again. */
const mark = (page: Page) => page.evaluate(() => void ((window as { mark?: boolean }).mark = true))
const marked = (page: Page) => page.evaluate(() => (window as { mark?: boolean }).mark === true)

test('a new event appears without a reload', async ({ page, request }) => {
  await heartbeat(request)
  await page.goto('/')
  await expect(header(page)).toHaveText('Live')
  await mark(page)
  await expect(row(page, 'NEWONE')).toHaveCount(0)

  await publish(request, event('NEWONE'))

  await expect(row(page, 'NEWONE')).toContainText('+18% · volume 12× usual')
  expect(await marked(page)).toBe(true)
})

test('an update changes its row in place', async ({ page, request }) => {
  await heartbeat(request)
  const older = event('UPDATED', { startedAt: new Date(Date.now() - 60_000).toISOString() })
  await publish(request, older)
  await publish(request, event('NEWER'))
  await page.goto('/')
  await expect(row(page, 'UPDATED')).toContainText('+18%')
  const order = await page.getByRole('heading', { level: 2 }).allTextContents()

  await publish(request, { ...older, phase: 'fading', priceChangePct: 11, updatedAt: new Date().toISOString() })

  await expect(row(page, 'UPDATED')).toContainText('+11%')
  await expect(row(page, 'UPDATED')).toContainText('fading')
  await expect(row(page, 'UPDATED')).toHaveCount(1)
  expect(await page.getByRole('heading', { level: 2 }).allTextContents()).toEqual(order)
})

test('recovers updates missed while disconnected', async ({ page, request }) => {
  let refuse = false
  let socket: WebSocketRoute | undefined
  await page.routeWebSocket('/ws', (ws) => {
    if (refuse) {
      void ws.close()
      return
    }
    ws.connectToServer()
    socket = ws
  })
  await heartbeat(request)
  const e = event('MISSED')
  await publish(request, e)
  await page.goto('/')
  await expect(header(page)).toHaveText('Live')
  await expect(row(page, 'MISSED')).toContainText('+18%')
  await mark(page)

  refuse = true
  await socket!.close()
  await expect(header(page)).toHaveText('Reconnecting')
  await publish(request, { ...e, priceChangePct: 25, peakPriceChangePct: 25, updatedAt: new Date().toISOString() })
  await expect(row(page, 'MISSED')).toContainText('+18%')
  const catchUp = page.waitForRequest(/\/api\/events\?sinceRevision=\d+/, { timeout: 20_000 })
  refuse = false

  await catchUp
  await expect(row(page, 'MISSED')).toContainText('+25%')
  await expect(header(page)).toHaveText('Live')
  expect(await marked(page)).toBe(true)
})

test('shows the delayed state', async ({ page, request }) => {
  await heartbeat(request, 3 * 60_000)
  await page.goto('/')

  await expect(header(page)).toHaveText('Scanner delayed, last update 3 min ago')
})

test.describe('on a narrow screen', () => {
  test.use({ viewport: { width: 360, height: 740 } })

  test('works at 360 px and by keyboard', async ({ page, request }) => {
    await heartbeat(request)
    const coin = 'AVERYLONGCOINNAMEWITHNOSPACESTOBREAKONATALL'
    await publish(request, event(coin, { level: 'alert', alertedAt: new Date().toISOString() }))
    await page.goto('/')
    await expect(row(page, coin)).toBeVisible()

    // The body clips sideways overflow, which would hide it from this measure.
    const overflow = await page.evaluate(() => {
      document.body.style.overflowX = 'visible'
      return document.documentElement.scrollWidth - document.documentElement.clientWidth
    })
    expect(overflow).toBe(0)

    const chart = page.getByRole('link', { name: `Chart, ${coin}` })
    const links = await page.getByRole('link').count()
    for (let i = 0; i < links && !(await chart.evaluate((el) => el === document.activeElement)); i++) {
      await page.keyboard.press('Tab')
    }
    await expect(chart).toBeFocused()
  })
})
