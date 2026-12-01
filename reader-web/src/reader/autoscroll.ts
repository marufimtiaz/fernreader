/**
 * C-132 (6): edge auto-scroll while a text selection is dragged in scrolled flow. The browser's own selection handles
 * (and the long press's finger) can't scroll foliate's scroller, so a selection could not grow past the screen. While
 * the app says a drag is on (`selectionDrag`: the selecting finger moves, or a handle is dragged) and the selection's
 * moving end (its focus) sits in an edge zone of the scroller, the text scrolls at a speed proportional to how far into
 * the zone it is. For the selecting finger, after each step the selection's moving end is put at the text now under
 * that same point, so the selection grows as the text moves. A handle's drag would end if the page changed the
 * selection (the WebView restarts its selection mode), so for a handle the page only scrolls and the handle extends the
 * selection to the text under it on its next move (a resting finger always moves a little). It stops when the drag
 * ends, the end leaves the zone, or the scroller's end is reached; the next change of the selection starts it again.
 * The app's Kotlin side has the same rule (EdgeScroll).
 */

/** The zone's depth: 48 CSS px (= dp in the WebView). */
export const EDGE_ZONE = 48
/** The speed at the very edge (and past it): CSS px per second. */
export const EDGE_MAX_SPEED = 1500
/**
 * A handle whose selection end has not moved for this long is taken as let go or at rest: the scroll stops (the WebView
 * does not always report a handle's release while the text moves under it). A resting finger moves the handle again
 * well within this while the text scrolls under it, and the next move starts the scroll again.
 */
export const HANDLE_IDLE_MS = 200

/**
 * Speed (CSS px per second; negative = up) for the moving end at [y] in a scroller spanning [top]..[bottom]: zero outside
 * the zones, growing linearly with the depth into a zone, [max] at the edge and beyond. Zero when the area can't hold two
 * zones.
 */
export function edgeSpeed(y: number, top: number, bottom: number, zone = EDGE_ZONE, max = EDGE_MAX_SPEED): number {
  if (zone <= 0 || bottom - top <= 2 * zone) return 0
  if (y < top + zone) return -max * Math.min(1, (top + zone - y) / zone)
  if (y > bottom - zone) return max * Math.min(1, (y - (bottom - zone)) / zone)
  return 0
}

export type Point = { x: number; y: number }

export interface AutoScrollHost {
  /** Scrolls the text by [dy] CSS px (whole px); returns how far it moved (0 at an end). */
  scroll(dy: number): number
  /** The scroller's visible span in host coordinates, or null (not scrolled flow, no book). */
  area(): { top: number; bottom: number } | null
  /** The selection's moving end (its focus) in host coordinates, or null when there is no selection. */
  focus(): Point | null
  /** Puts the selection's moving end at the text under host point [p]. */
  extendTo(p: Point): void
  /**
   * A handle came to rest after the text scrolled under it ([resting]: let go or held still), or moves again (false).
   * The WebView does not report the handle's release after the page scrolled under it; the app shows its card on this.
   */
  rest(resting: boolean): void
  now(): number
  frame(cb: () => void): number
  cancelFrame(id: number): void
}

export class EdgeAutoScroll {
  private dragging = false
  /** The page moves the selection's end itself as the text scrolls (the selecting finger); a handle does it itself. */
  private extend = false
  private id: number | null = null
  private at: Point | null = null
  private last = 0
  private carry = 0
  /** Where our last step put the moving end: a `selectionchange` that finds it there is ours, not the finger's. */
  private own: Point | null = null
  /** When the selection last changed by the finger or the handle (not by our steps). */
  private changedAt = 0
  /** This drag's handle scrolled the text: its rest is reported ([AutoScrollHost.rest]). */
  private scrolled = false
  private resting = false
  /** Handle: since when its moves keep the end out of the zones (0: in a zone). */
  private outSince = 0
  /**
   * The selecting finger's y (host px) as the app last sent it, or null: the zones are measured at the finger, which the
   * selection's end does not follow into a band without text (the bottom inset).
   */
  private finger: number | null = null

  constructor(private readonly host: AutoScrollHost) {}

  get running(): boolean { return this.id !== null }
  /** Why it last stopped (tests and diagnostics): lifted, zone, end, gone. */
  stopped = ''


  /**
   * The app's `selectionDrag`: a drag started ([on]; [extend]: the selecting finger, whose end the page moves itself as
   * the text scrolls; false: a handle, which the browser moves) or the finger lifted (false: stop now).
   */
  setDragging(on: boolean, extend = true, finger: number | null = null) {
    this.dragging = on
    this.extend = on && extend
    this.finger = on && extend ? finger : null
    if (!on) { this.stop('lifted'); this.scrolled = false; this.resting = false; return }
    if (this.finger !== null) this.follow(true) // the finger moved: into a zone, or out of it
  }

  /** The speed at the held point: the finger's place when the app sent it, else the selection's end's. */
  private speedAt(y: number, area: { top: number; bottom: number }): number {
    return edgeSpeed(this.finger ?? y, area.top, area.bottom)
  }

  /** The selection changed (the finger, a handle, or a step of ours): follow its moving end; start or stop. */
  selectionChanged() { this.follow(false) }

  private follow(fingerMoved: boolean) {
    if (!this.dragging) return
    const area = this.host.area()
    const p = this.host.focus()
    if (!fingerMoved && this.extend && p && this.own && this.running && Math.abs(p.x - this.own.x) < 1 && Math.abs(p.y - this.own.y) < 1) return // our step
    if (!this.extend && this.resting) { this.resting = false; this.host.rest(false) } // the handle moves again
    if (!area || !p) { this.stop('gone'); return }
    if (this.speedAt(p.y, area) === 0) {
      // Out of the zones. A handle held still over text that scrolls under it puts the end in a paragraph's gap now and
      // then, which snaps it to the paragraph before, out of the zone for a moment: a handle stops only once its moves
      // have kept the end out for a while (or it stops moving: the idle check). The finger is where its end is.
      const now = this.host.now()
      if (!this.extend && this.running) {
        if (!this.outSince) this.outSince = now
        if (now - this.outSince < HANDLE_IDLE_MS) { this.changedAt = now; return }
      }
      this.stop(`zone ${Math.round(p.y)}`)
      return
    }
    this.outSince = 0
    // the point the finger holds: inside the scroller, so the text under it can be found
    this.at = { x: p.x, y: Math.min(area.bottom - 1, Math.max(area.top + 1, p.y)) }
    this.changedAt = this.host.now()
    if (!this.running) {
      this.last = this.host.now()
      this.carry = 0
      this.id = this.host.frame(() => this.step())
    }
  }

  stop(why = 'stop') {
    this.outSince = 0
    if (this.id !== null || this.at !== null) this.stopped = why // it was running (a step clears id before it stops)
    if (this.id !== null) this.host.cancelFrame(this.id)
    this.id = null
    this.at = null
    this.own = null
    this.carry = 0
  }

  private step() {
    this.id = null
    const area = this.host.area()
    const at = this.at
    if (!this.dragging || !area || !at) { this.stop('gone'); return }
    const now = this.host.now()
    const dt = Math.min(50, Math.max(1, now - this.last)) / 1000
    this.last = now
    const v = this.speedAt(at.y, area)
    if (v === 0) { this.stop('zone'); return }
    if (!this.extend && now - this.changedAt > HANDLE_IDLE_MS) {
      this.stop('idle')
      if (this.scrolled && !this.resting) { this.resting = true; this.host.rest(true) }
      return
    }
    this.carry += v * dt
    const dy = Math.trunc(this.carry)
    if (dy !== 0) {
      const moved = this.host.scroll(dy)
      if (moved === 0) { this.stop('end'); return } // the end of what can scroll
      this.carry -= dy
      this.scrolled = true
      if (this.extend) {
        this.host.extendTo(at)
        this.own = this.host.focus()
      }
    }
    this.id = this.host.frame(() => this.step())
  }
}
