import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import type { Deps } from './connection'
import { LivePage } from './LivePage'
import '../index.css'
import './live.css'

const deps: Deps = {
  openSocket: () => new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws`),
  fetchEvents: async (query) => {
    const response = await fetch(`/api/events?${query}`)
    if (!response.ok) throw new Error(`The list failed with ${response.status}`)
    return response.json()
  },
  random: Math.random,
}

createRoot(document.getElementById('live')!).render(
  <StrictMode>
    <LivePage deps={deps} />
  </StrictMode>,
)
