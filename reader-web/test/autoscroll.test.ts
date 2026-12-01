import { describe, expect, it } from 'vitest'
import { EDGE_MAX_SPEED, EDGE_ZONE, EdgeAutoScroll, edgeSpeed, HANDLE_IDLE_MS, type AutoScrollHost, type Point } from '../src/reader/autoscroll'

describe('C-132 (6) edge speed', () => {
  it('is zero in the middle and grows linearly into each zone, capped at the edge', () => {
    const s = (y: number) => edgeSpeed(y, 0, 800)
    expect(s(400)).toBe(0)
    expect(s(EDGE_ZONE)).toBe(0)
    expect(s(800 - EDGE_ZONE)).toBe(0)
    expect(s(EDGE_ZONE / 2)).toBeCloseTo(-EDGE_MAX_SPEED / 2)
    expect(s(0)).toBeCloseTo(-EDGE_MAX_SPEED)
    expect(s(-30)).toBeCloseTo(-EDGE_MAX_SPEED)
    expect(s(800 - EDGE_ZONE / 4)).toBeCloseTo(EDGE_MAX_SPEED * 3 / 4)
    expect(s(900)).toBeCloseTo(EDGE_MAX_SPEED)
  })
  it('is zero when the area cannot hold two zones', () => {
    expect(edgeSpeed(5, 0, 2 * EDGE_ZONE)).toBe(0)
  })
})

/** A scroller of [height] px showing a long text: scrollTop moves the text; the focus is where the test or a step put it. */
class FakeHost implements AutoScrollHost {
  scrollTop = 0
  max = 5000
  t = 0
  frames: Array<() => void> = []
  focusAt: Point | null = null
  extended: Point[] = []
  rests: boolean[] = []
  rest(r: boolean) { this.rests.push(r) }
  constructor(readonly height = 800) {}
  scroll(dy: number) { const before = this.scrollTop; this.scrollTop = Math.max(0, Math.min(this.max, before + dy)); return this.scrollTop - before }
  area() { return { top: 0, bottom: this.height } }
  focus() { return this.focusAt }
  extendTo(p: Point) { this.extended.push(p); this.focusAt = { ...p } }
  now() { return this.t }
  frame(cb: () => void) { this.frames.push(cb); return this.frames.length }
  cancelFrame() { this.frames = [] }
  /** Runs [n] frames 16 ms apart. */
  run(n: number) { for (let i = 0; i < n; i++) { this.t += 16; const f = this.frames.shift(); if (!f) return; f() } }
}

describe('C-132 (6) edge auto-scroll', () => {
  it('does nothing until the app says a drag is on', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    h.focusAt = { x: 100, y: 795 }
    a.selectionChanged()
    expect(a.running).toBe(false)
  })

  it('scrolls down while the moving end is in the bottom zone, faster deeper in, and extends the selection to the held point', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    a.setDragging(true)
    h.focusAt = { x: 100, y: 800 - EDGE_ZONE / 2 }
    a.selectionChanged()
    expect(a.running).toBe(true)
    h.run(10)
    const half = h.scrollTop
    expect(half).toBeGreaterThan(0)
    expect(half).toBeCloseTo(EDGE_MAX_SPEED / 2 * 0.16, -1) // 10 frames of 16 ms at half speed
    expect(h.extended.length).toBeGreaterThan(0)
    expect(h.extended.every(p => p.x === 100 && p.y === 800 - EDGE_ZONE / 2)).toBe(true)
    // our own step's selectionchange does not stop or move it
    a.selectionChanged()
    expect(a.running).toBe(true)
    // deeper: faster
    h.focusAt = { x: 100, y: 799 }
    a.selectionChanged()
    const before = h.scrollTop
    h.run(10)
    expect(h.scrollTop - before).toBeGreaterThan(half * 1.5)
  })

  it('for the finger, the zones are measured at the finger the app reports (the end stays above a band without text)', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    h.focusAt = { x: 100, y: 670 } // the end, on the last line above a bottom band
    a.setDragging(true, true, 795) // the finger, in the band: in the zone
    expect(a.running).toBe(true)
    h.run(5)
    expect(h.scrollTop).toBeGreaterThan(0)
    expect(h.extended.every(p => p.y === 670)).toBe(true) // the selection grows at its end's line
    a.setDragging(true, true, 500) // the finger moved up, out of the zone
    expect(a.running).toBe(false)
  })

  it('scrolls up in the top zone', () => {
    const h = new FakeHost(); h.scrollTop = 1000
    const a = new EdgeAutoScroll(h)
    a.setDragging(true)
    h.focusAt = { x: 50, y: 4 }
    a.selectionChanged()
    h.run(5)
    expect(h.scrollTop).toBeLessThan(1000)
  })

  it('stops when the end leaves the zone, when the finger lifts, and at the end of the text', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    a.setDragging(true)
    h.focusAt = { x: 100, y: 790 }
    a.selectionChanged(); h.run(2)
    h.focusAt = { x: 100, y: 700 } // the finger moved up out of the zone
    a.selectionChanged()
    expect(a.running).toBe(false)
    h.focusAt = { x: 100, y: 790 }
    a.selectionChanged(); expect(a.running).toBe(true)
    a.setDragging(false) // lifted
    expect(a.running).toBe(false)
    expect(h.frames).toHaveLength(0)
    // at the end nothing moves: it stops instead of spending frames
    a.setDragging(true)
    h.scrollTop = h.max
    a.selectionChanged(); h.run(3)
    expect(a.running).toBe(false)
  })

  it('for a handle it only scrolls (the handle moves the end itself) and follows the end its moves put in the zone', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    a.setDragging(true, false)
    h.focusAt = { x: 100, y: 790 }
    a.selectionChanged()
    h.run(10)
    expect(h.scrollTop).toBeGreaterThan(0)
    expect(h.extended).toEqual([]) // the page never changes the selection
    // the handle's next move puts the end deeper: faster
    const before = h.scrollTop
    h.focusAt = { x: 100, y: 799 }
    a.selectionChanged()
    h.run(10)
    expect(h.scrollTop - before).toBeGreaterThan(before)
    // a move out of the zone for a moment (a paragraph's gap under the handle) does not stop it
    h.focusAt = { x: 100, y: 760 }
    a.selectionChanged()
    expect(a.running).toBe(true)
    h.focusAt = { x: 100, y: 795 }
    a.selectionChanged()
    h.run(2)
    expect(a.running).toBe(true)
    // moves that keep it out stop it
    h.focusAt = { x: 100, y: 500 }
    a.selectionChanged()
    h.t += HANDLE_IDLE_MS
    a.selectionChanged()
    expect(a.running).toBe(false)
    expect(a.stopped).toBe('zone 500')
  })

  it('for a handle it stops when the end has not moved for a while (let go, or at rest) and starts again on a move', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    a.setDragging(true, false)
    h.focusAt = { x: 100, y: 790 }
    a.selectionChanged()
    h.run(Math.ceil(HANDLE_IDLE_MS / 16) + 2)
    expect(a.running).toBe(false)
    expect(a.stopped).toBe('idle')
    expect(h.rests).toEqual([true]) // the app shows its card: the WebView won't report the release
    a.selectionChanged() // the handle moved
    expect(a.running).toBe(true)
    expect(h.rests).toEqual([true, false])
    a.setDragging(false)
    expect(h.rests).toEqual([true, false])
  })

  it('keeps sub-pixel speeds by carrying the remainder', () => {
    const h = new FakeHost(); const a = new EdgeAutoScroll(h)
    a.setDragging(true)
    h.focusAt = { x: 100, y: 800 - EDGE_ZONE + 0.5 } // barely in: a fraction of a px per frame
    a.selectionChanged()
    h.run(60)
    expect(a.running).toBe(true)
    expect(h.scrollTop).toBeGreaterThan(0)
  })
})
