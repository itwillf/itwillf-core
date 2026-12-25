import { ago, exchangeName, marketText, multiple, percent, safeUrl, since } from './format'
import type { LiveEvent } from './types'

interface Props {
  event: LiveEvent
  serverNow: number
  /** Arrived after the first list, so it is highlighted briefly. */
  isNew?: boolean
}

export function EventRow({ event: e, serverNow, isNew }: Props) {
  const change = [
    e.direction !== 'none' && percent(e.priceChangePct),
    e.volumeMultiple != null && `volume ${multiple(e.volumeMultiple)} usual`,
  ].filter(Boolean)
  const context = [
    [...new Set(e.venues.map((v) => exchangeName(v.exchange)))].join(', '),
    marketText(e.market),
  ].filter(Boolean)
  const chart = safeUrl(e.chartUrl)

  return (
    <li className={`row ${e.level}${isNew ? ' new' : ''}`}>
      <div className="title">
        {e.level === 'alert' && <strong className="badge">ALERT</strong>}
        <h2>{e.headline}</h2>
        <span className="phase">{e.dataInterrupted ? 'data interrupted' : e.phase}</span>
      </div>
      {change.length > 0 && <p className="change">{change.join(' · ')}</p>}
      {context.length > 0 && <p>{context.join(' · ')}</p>}
      {e.listedAt && <p>New listing · trading for {since(e.listedAt, serverNow)}</p>}
      <div className="foot">
        <span>started {ago(e.startedAt, serverNow)}</span>
        <span className="links">
          {chart && <ExternalLink href={chart} label={`Chart, ${e.coin}`} text="Chart" />}
          {e.venues.map((v) => (
            <ExternalLink
              key={`${v.exchange} ${v.pair}`}
              href={safeUrl(v.url)}
              label={`${exchangeName(v.exchange)}, ${e.coin}`}
              text={exchangeName(v.exchange)}
            />
          ))}
        </span>
      </div>
    </li>
  )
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
