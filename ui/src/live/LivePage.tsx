import { useEffect, useState } from 'react'
import { LiveConnection, type Deps } from './connection'
import { EventRow } from './EventRow'
import { emptyText, exchangeList, headerText } from './format'
import { emptyState, visibleEvents, type LiveState } from './state'
import type { LiveEvent, Status } from './types'

export interface Arrivals {
  /** Ids of every row that appeared after the first list. */
  newRows: ReadonlySet<string>
  /** Events that have just become alerts: new ones, and moves promoted. */
  alerts: LiveEvent[]
}

/**
 * Tells what has arrived since the first list, which is the first one seen while connected.
 * Returns null when nothing has.
 */
export function arrivalTracker(): (events: LiveEvent[], connected: boolean) => Arrivals | null {
  let listed = false
  const rows = new Set<string>()
  const alerted = new Set<string>()
  let newRows: ReadonlySet<string> = new Set()

  return (events, connected) => {
    if (!connected) return null
    const added = events.filter((e) => !rows.has(e.id))
    const alerts = events.filter((e) => e.level === 'alert' && !alerted.has(e.id))
    added.forEach((e) => rows.add(e.id))
    alerts.forEach((e) => alerted.add(e.id))
    if (!listed) {
      listed = true
      return null
    }
    if (added.length === 0 && alerts.length === 0) return null
    newRows = new Set([...newRows, ...added.map((e) => e.id)])
    return { newRows, alerts }
  }
}

/** `deps` must stay the same object: a new one reconnects. */
export function LivePage({ deps }: { deps: Deps }) {
  const [view, setView] = useState({ state: emptyState, connected: false })
  const [newRows, setNewRows] = useState<ReadonlySet<string>>(new Set<string>())
  const [announced, setAnnounced] = useState<LiveEvent[]>([])
  const [, setTick] = useState(0)

  useEffect(() => {
    const track = arrivalTracker()
    const connection = new LiveConnection(deps, (state, connected) => {
      setView({ state, connected })
      const arrivals = track(visibleEvents(state), connected)
      if (arrivals) {
        setNewRows(arrivals.newRows)
        if (arrivals.alerts.length > 0) setAnnounced(arrivals.alerts)
      }
    })
    connection.start()
    return () => connection.stop()
  }, [deps])

  // Only the times change from one second to the next.
  useEffect(() => {
    const timer = setInterval(() => setTick((n) => n + 1), 1000)
    return () => clearInterval(timer)
  }, [])

  return (
    <LiveView
      {...view}
      serverNow={Date.now() + view.state.clockOffsetMs}
      newRows={newRows}
      announced={announced}
    />
  )
}

interface ViewProps {
  state: LiveState
  connected: boolean
  serverNow: number
  newRows: ReadonlySet<string>
  announced: LiveEvent[]
}

export function LiveView({ state, connected, serverNow, newRows, announced }: ViewProps) {
  const events = visibleEvents(state)
  const status = headerText(connected, state.status, serverNow)

  return (
    <div className="page live">
      <header>
        <h1>ItWillF</h1>
        <span className={status.startsWith('Live') ? 'status up' : 'status'}>{status}</span>
        <Watching status={state.status} />
      </header>
      <main>
        {events.length === 0 ? (
          <p className="empty">{emptyText(connected, state.status, serverNow)}</p>
        ) : (
          <ul>
            {events.map((e) => (
              <EventRow key={e.id} event={e} serverNow={serverNow} isNew={newRows.has(e.id)} />
            ))}
          </ul>
        )}
      </main>
      {/* Read out by screen readers. Keyed, so that a repeated headline is read again. */}
      <div role="status" className="hidden">
        {announced.map((e) => (
          <p key={e.id}>{e.headline}</p>
        ))}
      </div>
      <footer>
        <span>Describes unusual activity. Not financial advice.</span>
        <a href="https://github.com/itwillf/itwillf-core">GitHub</a>
      </footer>
    </div>
  )
}

function Watching({ status }: { status: Status | null }) {
  if (!status?.scanner) return null
  const { pairCount, exchanges } = status.scanner
  const on = exchanges.length > 0 ? ` on ${exchangeList(exchanges.map((x) => x.exchange))}` : ''
  return (
    <p className="watching">
      Watching {pairCount.toLocaleString('en-US')} {pairCount === 1 ? 'pair' : 'pairs'}
      {on}
    </p>
  )
}
