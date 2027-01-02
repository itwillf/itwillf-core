import { ago, exchangeName, marketText, multiple, percent, safeUrl, since } from './format'
import type { Direction, LiveEvent, Venue } from './types'

const ARROWS: Record<Direction, string> = { up: '▲', down: '▼', none: '◆' }
const COLOURS: Record<Direction, string> = { up: 'rising', down: 'falling', none: '' }

interface Props {
  event: LiveEvent
  serverNow: number
  /** Arrived after the first list, so it is highlighted briefly. */
  isNew?: boolean
}

export function EventRow({ event: e, serverNow, isNew }: Props) {
  const change = e.direction !== 'none' && percent(e.priceChangePct)
  const volume = e.volumeMultiple != null && `volume ${multiple(e.volumeMultiple)} usual`
  const context = [
    [...new Set(e.venues.map((v) => exchangeName(v.exchange)))].join(', '),
    marketText(e.market),
  ].filter(Boolean)
  const chart = safeUrl(e.chartUrl)
  const venues = e.venues.map((v) => ({ ...v, name: venueName(v, e) }))

  return (
    <li className={`row ${e.level}${isNew ? ' new' : ''}`}>
      <div className="title">
        {e.level === 'alert' && <strong className="badge">ALERT</strong>}
        <h2>
          <span className={`arrow ${COLOURS[e.direction] ?? ''}`} aria-hidden="true">
            {ARROWS[e.direction] ?? ARROWS.none}
          </span>
          {withoutEmoji(e.headline)}
        </h2>
        <span className="phase">{e.dataInterrupted ? 'data interrupted' : e.phase}</span>
      </div>
      {(change || volume) && (
        <p className="change">
          {change && <span className={colourOf(e.priceChangePct)}>{change}</span>}
          {change && volume && ' · '}
          {volume}
        </p>
      )}
      {context.length > 0 && <p>{context.join(' · ')}</p>}
      {e.listedAt && <p>New listing · trading for {since(e.listedAt, serverNow)}</p>}
      <div className="foot">
        <span>started {ago(e.startedAt, serverNow)}</span>
        <span className="links">
          {chart && <ExternalLink href={chart} label={`Chart, ${e.coin}`} text="Chart" />}
          {venues.map((v) => (
            <ExternalLink
              key={`${v.exchange} ${v.pair}`}
              href={safeUrl(v.url)}
              label={`${v.name}, ${e.coin}`}
              text={v.name}
            />
          ))}
        </span>
      </div>
    </li>
  )
}

/** By the change that is shown, which can differ from the direction once a move has turned back. */
function colourOf(changePct: number): string {
  return changePct > 0 ? COLOURS.up : changePct < 0 ? COLOURS.down : ''
}

/** Headlines start with an emoji for Telegram. Its triangles are both red, so the page draws its own. */
function withoutEmoji(headline: string): string {
  return headline.replace(/^(?:🔺|🔻|🔹)\s*/u, '')
}

/** The exchange, with the pair when the event has more than one there. */
function venueName(venue: Venue, { coin, venues }: LiveEvent): string {
  const exchange = exchangeName(venue.exchange)
  if (venues.filter((v) => v.exchange === venue.exchange).length < 2) return exchange
  const { pair } = venue
  // "XYZ (Bybit)" is an XYZ that is another coin than that of the other exchange.
  const suffix = ` (${exchange})`
  const ticker = coin.endsWith(suffix) ? coin.slice(0, -suffix.length) : coin
  // XYZUSDT reads better as XYZ/USDT. A pair that does not start with the coin stays as it is.
  const quote = pair.startsWith(ticker) ? pair.slice(ticker.length) : ''
  return `${exchange} ${/^[A-Z]/.test(quote) ? `${ticker}/${quote}` : pair}`
}

/** Just the text when there is no address to link to. */
function ExternalLink({ href, label, text }: { href: string | undefined; label: string; text: string }) {
  return href ? (
    <a href={href} aria-label={label} target="_blank" rel="noopener noreferrer">
      {text}
    </a>
  ) : (
    <span>{text}</span>
  )
}
