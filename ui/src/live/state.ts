import type { EventsReply, LiveEvent, Status } from './types'

export interface LiveState {
  /** By id. Events merged away stay as markers, so that older news cannot bring them back. */
  events: ReadonlyMap<string, LiveEvent>
  revision: number
  /** Events at or below this revision are old news: the map already accounts for them. */
  completeTo: number
  status: Status | null
  clockOffsetMs: number // server time minus browser time
}

export const emptyState: LiveState = {
  events: new Map(),
  revision: 0,
  completeTo: 0,
  status: null,
  clockOffsetMs: 0,
}

const VISIBLE = 50
const MARKERS = 200

export function applyEvent(s: LiveState, e: LiveEvent): LiveState {
  if (e.revision <= s.completeTo || !isNewer(e, s.events.get(e.id))) {
    return s
  }
  const events = new Map(s.events).set(e.id, e)
  return bounded({ ...s, events, revision: Math.max(s.revision, e.revision) })
}

/** A reset reply replaces the list, even with a lower revision; any other is merged into it. */
export function applyReply(s: LiveState, r: EventsReply): LiveState {
  const events = new Map(r.reset ? [] : s.events)
  for (const e of r.events) {
    if (isNewer(e, events.get(e.id))) {
      events.set(e.id, e)
    }
  }
  // The latest list leaves merged events out, so only completeTo keeps older news of them away.
  return bounded({
    ...s,
    events,
    revision: r.reset ? r.revision : Math.max(s.revision, r.revision),
    completeTo: r.reset ? r.revision : Math.max(s.completeTo, r.revision),
  })
}

export function applyStatus(s: LiveState, status: Status, browserNow: number): LiveState {
  return { ...s, status, clockOffsetMs: Date.parse(status.serverTime) - browserNow }
}

export function visibleEvents(s: LiveState): LiveEvent[] {
  return [...s.events.values()].filter((e) => !isMerged(e)).sort(newestStartFirst).slice(0, VISIBLE)
}

function isNewer(e: LiveEvent, known: LiveEvent | undefined): boolean {
  return known === undefined || e.revision > known.revision
}

function isMerged(e: LiveEvent): boolean {
  return e.endReason === 'merged'
}

function newestStartFirst(a: LiveEvent, b: LiveEvent): number {
  return Date.parse(b.startedAt) - Date.parse(a.startedAt) || (a.id < b.id ? -1 : 1)
}

/**
 * Drops what no longer fits: events past the newest 50 and all but the latest 200 markers.
 * The server sends changes in revision order, so completeTo can rise to the newest marker
 * dropped: anything at or below it that still arrives is old. Dropped rows do not raise it. A
 * reply can hold a row newer than the changes the socket has delivered so far, and an older
 * message for a dropped row only sorts it past the newest 50 again.
 */
function bounded(s: LiveState): LiveState {
  const all = [...s.events.values()]
  const rows = all.filter((e) => !isMerged(e)).sort(newestStartFirst).slice(VISIBLE)
  const markers = all.filter(isMerged).sort((a, b) => b.revision - a.revision).slice(MARKERS)
  if (rows.length === 0 && markers.length === 0) {
    return s
  }
  const events = new Map(s.events)
  let completeTo = s.completeTo
  for (const e of rows) {
    events.delete(e.id)
  }
  for (const e of markers) {
    events.delete(e.id)
    completeTo = Math.max(completeTo, e.revision)
  }
  return { ...s, events, completeTo }
}
