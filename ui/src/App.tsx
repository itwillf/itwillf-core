import { useEffect, useRef } from 'react'

// Placeholder page until the live list of detections (REST for the first
// load, WebSocket for updates) lands. Brand: see brand/README.md.

const LETTERS = ['I', 'T', 'W', 'I', 'L', 'L', 'F']
// Resting vertical offset of each letter, as a share of half the letter height.
const BASE = [0.1, -0.06, 0.14, -0.12, 0.04, 0.18, -0.16]

function Wordmark() {
  const markRef = useRef<HTMLDivElement>(null)
  const wordRef = useRef<HTMLHeadingElement>(null)
  const lineRef = useRef<SVGPolylineElement>(null)
  const dotRef = useRef<SVGCircleElement>(null)

  useEffect(() => {
    const mark = markRef.current!, word = wordRef.current!
    const line = lineRef.current!, dot = dotRef.current!
    const els = [...word.children] as HTMLElement[]
    const still = matchMedia('(prefers-reduced-motion: reduce)').matches
    let frame = 0

    // Shift each letter like a price chart and join their tops with a line.
    const draw = (t: number) => {
      const h = word.clientHeight
      const box = mark.getBoundingClientRect()
      const pts = els.map((e, i) => {
        const off = (BASE[i] + (still ? 0 : 0.05 * Math.sin(t / 1400 + i * 1.7))) * h * 0.5
        e.style.transform = `translateY(${off}px)`
        const r = e.getBoundingClientRect()
        return [r.left - box.left + r.width / 2, r.top - box.top + h * 0.08]
      })
      line.setAttribute('points', pts.map((p) => p.join(',')).join(' '))
      const [x, y] = pts[pts.length - 1]
      dot.setAttribute('cx', String(x))
      dot.setAttribute('cy', String(y))
      dot.setAttribute('r', String(Math.max(6, h * 0.035)))
    }
    const loop = (t: number) => {
      draw(t)
      frame = requestAnimationFrame(loop)
    }

    let alive = true
    document.fonts.ready.then(() => {
      if (!alive) return
      if (still) draw(0)
      else frame = requestAnimationFrame(loop)
    })
    const ro = new ResizeObserver(() => draw(performance.now()))
    ro.observe(mark)
    return () => {
      alive = false
      cancelAnimationFrame(frame)
      ro.disconnect()
    }
  }, [])

  return (
    <div className="mark" ref={markRef}>
      <h1 ref={wordRef} aria-label="ITWILLF">
        {LETTERS.map((l, i) => (
          <i key={i} aria-hidden="true">{l}</i>
        ))}
      </h1>
      <svg aria-hidden="true">
        <polyline ref={lineRef} />
        <circle ref={dotRef} r="8" />
      </svg>
    </div>
  )
}

export default function App() {
  return (
    <div className="page">
      <header>
        <b>ItWillF</b>
        <span>Crypto market anomaly scanner</span>
      </header>
      <main>
        <Wordmark />
        <div className="under">
          <blockquote>
            It will fluctuate.
            <cite>J.P. Morgan, asked what the market would do</cite>
          </blockquote>
          <div className="note">
            <p>
              A live scanner that spots unusual price and volume moves across crypto exchanges is on
              its way. It is open source and built by an automated AI pipeline, in public.
            </p>
            <a className="btn" href="https://github.com/itwillf/itwillf-core">
              Follow along on GitHub
            </a>
          </div>
        </div>
      </main>
      <footer>
        <span>itwillf.com</span>
        <span>Coming soon · MIT licensed</span>
      </footer>
    </div>
  )
}
