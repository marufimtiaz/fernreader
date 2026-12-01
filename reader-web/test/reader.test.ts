import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import type { FromWeb, ToWeb } from '../src/bridge/protocol'

// foliate-js is replaced by a fake <foliate-view>: these tests cover the Reader's open/close/warm-reopen logic only.
const h = vi.hoisted(() => ({ makeLoader: vi.fn(), epubInit: vi.fn(), packageProblem: vi.fn() }))
vi.mock('../vendor/foliate-js/view.js', () => ({}))
vi.mock('../vendor/foliate-js/epub.js', () => ({ EPUB: class { init() { return h.epubInit() } } }))
vi.mock('../src/reader/loader', () => ({ makeLoader: h.makeLoader, packageProblem: h.packageProblem }))

import { Bridge } from '../src/bridge/bridge'
import { Reader } from '../src/reader/reader'

// C-069: the clock is fake (beforeEach), so a step that waits for timers advances them instead of racing real time on a
// loaded host; advanceTimersByTimeAsync also flushes the promise chains between timers.
const tick = () => new Promise(r => setTimeout(r, 0)) // foliate moves asynchronously (a fake timer: steps advance it)

class FakeView extends HTMLElement {
  static all: FakeView[] = []
  renderer: any = Object.assign(document.createElement('div'), { setStyles: vi.fn(), getContents: () => [] })
  lastLocation: any = null
  open = vi.fn(async () => {})
  static initHook: ((v: FakeView, lastLocation: string | null | undefined) => Promise<void>) | null = null
  init = vi.fn(async ({ lastLocation }: { lastLocation?: string | null }) => {
    if (FakeView.initHook) return FakeView.initHook(this, lastLocation)
    await tick(); this.relocateTo(lastLocation ?? 'cfi-start')
  })
  goTo = vi.fn(async (t: string): Promise<object | undefined> => { await tick(); this.relocateTo(t); return {} })
  close = vi.fn()
  getCFI = vi.fn((_index: number, range?: Range) => `cfi-hit:${range?.toString()}`)
  addAnnotation = vi.fn(async (_a: { value: string }) => ({}))
  deleteAnnotation = vi.fn(async (_a: { value: string }) => ({}))
  resolveNavigation = vi.fn((cfi: string) => ({ index: 2, anchor: (d: Document) => `range-in-${d ? 'doc' : 'none'}:${cfi}` }))
  // Like foliate's paginator: a turn takes a while, and a turn asked for meanwhile is ignored (resolves at once).
  page = 0
  locked = false
  turnsMade: string[] = []
  next = vi.fn(() => this.turnBy(1))
  prev = vi.fn(() => this.turnBy(-1))
  async turnBy(d: number) {
    if (this.locked || !this.lastLocation) return
    this.locked = true
    await tick(); this.page += d; this.turnsMade.push(d > 0 ? 'next' : 'prev'); this.relocateTo(`p${this.page}`)
    await tick(); this.locked = false
  }
  /** The fixed-layout renderer (foliate-fxl) has no setStyles (F-082). */
  static fxl = false
  constructor() {
    super(); FakeView.all.push(this)
    if (FakeView.fxl) this.renderer = Object.assign(document.createElement('foliate-fxl'), { getContents: () => [] })
    this.renderer.goTo = vi.fn(async ({ index }: { index: number }) => { await tick(); this.relocateTo(`start-of-${index}`) })
  }
  relocateTo(cfi: string) {
    this.lastLocation = { cfi, fraction: 0.25, section: { current: 1, total: 3 }, tocItem: { href: 'c1.xhtml' } }
    this.dispatchEvent(new CustomEvent('relocate', { detail: this.lastLocation }))
  }
}

const doc = (body: string) => async () => new DOMParser().parseFromString(`<html><body>${body}</body></html>`, 'text/html')
const book = () => ({ sections: [{ id: 'a' }, { id: 'b' }, { id: 'c', createDocument: doc('<p>Battle of Borodinó began</p>') }], toc: [], metadata: { title: 'T', identifier: 'id' }, resolveHref: () => ({ index: 0 }) })
const settle = () => vi.advanceTimersByTimeAsync(40)

let sent: FromWeb[]
let bridge: Bridge
const send = (m: ToWeb) => bridge.receive(JSON.stringify(m))
const open = (sessionId: string, position: string | null = null, history?: string[]) =>
  send({ v: 1, type: 'open', sessionId, position, texts: { missingPart: 'missing' }, ...(history ? { history } : {}) })
const types = () => sent.map(m => m.type)

beforeAll(() => {
  customElements.define('foliate-view', FakeView)
  globalThis.requestAnimationFrame = (cb: FrameRequestCallback) => setTimeout(() => cb(0), 0) as unknown as number
})
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
  FakeView.all = []; FakeView.initHook = null; FakeView.fxl = false; document.body.innerHTML = ''
  h.makeLoader.mockReset().mockResolvedValue({ has: () => true })
  h.epubInit.mockReset().mockImplementation(async () => book())
  h.packageProblem.mockReset().mockResolvedValue(null)
  sent = []
  // Page counts are the counter's business (counter.test.ts, and 'screen-page counter' below); these tests follow the
  // open/turn/seek sequence.
  counting = []
  bridge = new Bridge(json => { const m = JSON.parse(json); if (m.type === 'pageCounts' || m.type === 'countReady') counting.push(m); else sent.push(m) })
  new Reader(bridge)
})
let counting: FromWeb[]
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks() })

describe('Reader open', () => {
  it('a fixed-layout book (renderer without setStyles) opens: opened, relocate, painted, no error (F-082)', async () => {
    FakeView.fxl = true
    open('s1', null); await settle(); await settle()
    expect(types()).not.toContain('error')
    expect(types()).toEqual(expect.arrayContaining(['opened', 'relocate', 'painted']))
  })

  it('first open sends opened, relocate, painted', async () => {
    open('s1', 'cfi-a'); await settle(); await settle()
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
    expect(sent[1]).toMatchObject({ sessionId: 's1', cfi: 'cfi-a', fraction: 0.25, sectionIndex: 1, tocHref: 'c1.xhtml' })
    expect(FakeView.all).toHaveLength(1)
  })

  it('opened carries the section sizes foliate maps a seek fraction with: 0 for non-linear or empty sections (C-073)', async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), sections: [{ id: 'a', size: 100 }, { id: 'b', size: 50, linear: 'no' }, { id: 'c', size: 0 }, { id: 'd', size: 300 }] }))
    open('s1', null); await settle(); await settle()
    expect(sent[0]).toMatchObject({ type: 'opened', sections: 4, sizes: [100, 0, 0, 300] })
  })

  // C-048: foliate's own failure ("Failed to load container file", or a script error on an empty spine) is replaced
  // by a kind the app words clearly; other failures keep foliate's message.
  for (const kind of ['no_package', 'nothing_readable'] as const) {
    it(`an open that fails for a package problem reports '${kind}', not the script error`, async () => {
      h.epubInit.mockImplementation(async () => { throw new TypeError("Cannot destructure property 'parentNode' of 'undefined'") })
      h.packageProblem.mockResolvedValue(kind)
      open('s1'); await settle()
      expect(sent).toEqual([expect.objectContaining({ type: 'error', sessionId: 's1', kind })])
    })
  }
  // C-049: the identity check over the corpus reads the identifier the open would report, without laying out the book.
  it('the identify test hook reports the identifier opened would send, without opening a view', async () => {
    const hook = (window as any).__readerTest
    hook.identify('s9')
    await settle()
    expect(hook.identity('s9')).toEqual({ identifier: 'id' })
    expect(FakeView.all).toHaveLength(0)
    expect(sent).toEqual([])
  })
  it('any other open failure stays open_failed with its message', async () => {
    h.epubInit.mockImplementation(async () => { throw new Error('XML parse error') })
    open('s1'); await settle()
    expect(sent).toEqual([expect.objectContaining({ type: 'error', kind: 'open_failed', message: 'XML parse error' })])
  })
})

describe('warm reopen (P-016)', () => {
  it('reuses the laid-out view for the same session: no parse, no new view, same event sequence', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    v.relocateTo('cfi-b') // the reader turned pages
    send({ v: 1, type: 'close' }); await settle()
    expect(v.isConnected).toBe(true) // kept, hidden
    expect(v.close).not.toHaveBeenCalled()
    sent = []

    open('s1', 'cfi-b'); await settle()
    expect(h.makeLoader).toHaveBeenCalledTimes(1)
    expect(FakeView.all).toHaveLength(1)
    expect(v.open).toHaveBeenCalledTimes(1)
    expect(v.goTo).not.toHaveBeenCalled() // already there
    expect(v.style.visibility).toBe('')
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
    expect(sent[1]).toMatchObject({ sessionId: 's1', cfi: 'cfi-b' })
  })

  it('moves the kept view when the requested position differs', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'close' }); sent = []
    open('s1', 'cfi-z'); await settle()
    expect(v.goTo).toHaveBeenCalledWith('cfi-z')
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
    expect(sent[1]).toMatchObject({ cfi: 'cfi-z' })
  })

  it('stays where it was when the requested position no longer resolves', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    v.goTo.mockResolvedValueOnce(undefined) // foliate: logged and resolved undefined
    send({ v: 1, type: 'close' }); sent = []
    open('s1', 'cfi-gone'); await settle()
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
    expect(sent[1]).toMatchObject({ cfi: 'cfi-a' })
  })

  it('hides the kept view and drops its events while closed', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'close' }); sent = []
    expect(v.style.visibility).toBe('hidden')
    v.relocateTo('cfi-q'); await settle()
    expect(sent).toEqual([])
  })

  it('opening another book destroys the kept view (one warm book)', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'close' })
    open('s2', null); await settle()
    expect(v.close).toHaveBeenCalled()
    expect(v.isConnected).toBe(false)
    expect(FakeView.all).toHaveLength(2)
    expect(h.makeLoader).toHaveBeenCalledTimes(2)
    expect(document.querySelectorAll('foliate-view')).toHaveLength(1)
  })

  it('a close during a warm reopen drops its events (stale token)', async () => {
    open('s1', 'cfi-a'); await settle()
    send({ v: 1, type: 'close' }); sent = []
    open('s1', 'cfi-z'); send({ v: 1, type: 'close' }); await settle()
    expect(types()).not.toContain('relocate')
    expect(types()).not.toContain('painted')
  })
})

describe('page turns (F-030)', () => {
  const turned = () => sent.filter(m => m.type === 'relocate').map(m => (m as { cfi: string }).cfi)

  it('three quick nexts turn three pages, in order', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    send({ v: 1, type: 'next' }); send({ v: 1, type: 'next' }); send({ v: 1, type: 'next' }); await settle()
    expect(v.turnsMade).toEqual(['next', 'next', 'next'])
    expect(turned()).toEqual(['p1', 'p2', 'p3'])
  })

  it('a next/prev mix keeps its order', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'next' }); send({ v: 1, type: 'next' }); send({ v: 1, type: 'prev' }); await settle()
    expect(v.turnsMade).toEqual(['next', 'next', 'prev'])
    expect(v.page).toBe(1)
  })

  it('turns sent while the book is still opening are applied after it settles', async () => {
    let release!: () => void
    h.epubInit.mockImplementation(() => new Promise(r => { release = () => r(book()) }))
    open('s1', 'cfi-a')
    send({ v: 1, type: 'next' }); send({ v: 1, type: 'next' }) // no view yet
    await settle()
    release(); await settle()
    const v = FakeView.all[0]
    expect(v.turnsMade).toEqual(['next', 'next'])
    expect(turned()).toEqual(['cfi-a', 'p1', 'p2']) // the seek first, then the turns
  })

  it('keeps at most three pending turns', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    for (let i = 0; i < 6; i++) send({ v: 1, type: 'next' })
    await settle()
    expect(v.turnsMade).toHaveLength(3)
  })

  it('close drops pending turns', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'next' }); send({ v: 1, type: 'next' }); send({ v: 1, type: 'close' }); await settle()
    expect(v.turnsMade.length).toBeLessThanOrEqual(1) // the one already running may finish
    sent = []
    open('s1', v.lastLocation.cfi); await settle()
    expect(v.turnsMade.length).toBeLessThanOrEqual(1)
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
  })
})

describe('initial seek (I1) and goTo during open (C1, F-037)', () => {
  const relocates = () => sent.filter(m => m.type === 'relocate').map(m => (m as { cfi: string }).cfi)

  it('relocates foliate emits while seeking to the saved position are not sent; the landed one is', async () => {
    FakeView.initHook = async (v, lastLocation) => { v.relocateTo('cfi-chapter-start'); await tick(); v.relocateTo(lastLocation ?? 'cfi-start') }
    open('s1', 'cfi-saved'); await settle()
    expect(relocates()).toEqual(['cfi-saved'])
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
  })

  it('a goTo that arrives while the book is still opening is applied after the open settles', async () => {
    let release!: () => void
    h.epubInit.mockImplementation(() => new Promise(r => { release = () => r(book()) }))
    open('s1', null)
    send({ v: 1, type: 'goTo', target: 'cfi-saved', id: 1 }) // no view yet
    await settle()
    release(); await settle()
    const v = FakeView.all[0]
    expect(v.goTo).toHaveBeenCalledWith('cfi-saved')
    expect(relocates()).toEqual(['cfi-start', 'cfi-saved'])
    const noPaint = sent.filter(m => m.type !== 'painted')
    expect(noPaint.at(-2)).toMatchObject({ type: 'relocate', cfi: 'cfi-saved' })
    expect(noPaint.at(-1)).toEqual({ v: 1, type: 'seeked', sessionId: 's1', id: 1 })
  })

  it('a goTo during the first layout (view.init running) waits for it', async () => {
    let releaseInit!: () => void
    const order: string[] = []
    FakeView.initHook = v => new Promise<void>(r => { releaseInit = () => { order.push('init'); v.relocateTo('cfi-start'); r() } })
    open('s1', null); await settle()
    const v = FakeView.all[0]
    v.goTo.mockImplementation(async (t: string) => { order.push('goTo'); v.relocateTo(t); return {} })
    send({ v: 1, type: 'goTo', target: 'cfi-saved', id: 2 }); await settle()
    expect(order).toEqual([])
    releaseInit(); await settle()
    expect(order).toEqual(['init', 'goTo'])
    expect(v.lastLocation.cfi).toBe('cfi-saved')
    expect(sent.filter(m => m.type !== 'painted').at(-1)).toEqual({ v: 1, type: 'seeked', sessionId: 's1', id: 2 })
  })

  it('a goTo without id (TOC jump) sends one relocate and no seeked', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    v.goTo.mockImplementation(async (t: string) => { v.relocateTo('cfi-section-start'); await tick(); v.relocateTo(t); return {} })
    sent = []
    send({ v: 1, type: 'goTo', target: 'c2.xhtml' }); await settle()
    expect(relocates()).toEqual(['c2.xhtml'])
    expect(types()).not.toContain('seeked')
  })

  it('a goTo that does not resolve still answers seeked (from where the view is)', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    v.goTo.mockResolvedValueOnce(undefined)
    sent = []
    send({ v: 1, type: 'goTo', target: 'cfi-gone', id: 3 }); await settle()
    expect(relocates()).toEqual(['cfi-start'])
    expect(sent.filter(m => m.type !== 'painted').at(-1)).toEqual({ v: 1, type: 'seeked', sessionId: 's1', id: 3 })
  })

  it('a goToFraction with id (slider seek) answers seeked after its relocate; without id it does not', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0] as any
    v.goToFraction = vi.fn(async (f: number) => { await tick(); v.relocateTo(`frac-${f}`) })
    sent = []
    send({ v: 1, type: 'goToFraction', fraction: 0.5 }); await settle()
    expect(types()).not.toContain('seeked')
    sent = []
    send({ v: 1, type: 'goToFraction', fraction: 0.75, id: 4 }); await settle()
    expect(v.goToFraction).toHaveBeenLastCalledWith(0.75)
    const noPaint = sent.filter(m => m.type !== 'painted')
    expect(noPaint.at(-2)).toMatchObject({ type: 'relocate', cfi: 'frac-0.75' })
    expect(noPaint.at(-1)).toEqual({ v: 1, type: 'seeked', sessionId: 's1', id: 4 })
  })

  it('a goTo queued for a book that was closed is dropped', async () => {
    let release!: () => void
    h.epubInit.mockImplementation(() => new Promise(r => { release = () => r(book()) }))
    open('s1', null)
    send({ v: 1, type: 'goTo', target: 'cfi-saved', id: 1 })
    await settle()
    send({ v: 1, type: 'close' })
    release(); await settle()
    expect(types()).not.toContain('seeked')
  })
})

describe('stale events', () => {
  it('a throwing goTo on warm reopen stays at the kept location', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    v.goTo.mockRejectedValueOnce(new Error('bad target'))
    send({ v: 1, type: 'close' }); sent = []
    vi.spyOn(console, 'warn').mockImplementation(() => {}) // printing the error can outlast settle()
    open('s1', 'cfi-bad'); await settle()
    expect(types()).toEqual(['opened', 'relocate', 'painted'])
    expect(sent[1]).toMatchObject({ cfi: 'cfi-a' })
  })

  it('painted is dropped when a close comes between relocate and paint', async () => {
    open('s1', 'cfi-a'); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'close' })
    open('s1', 'cfi-a') // reopen sends relocate synchronously, paint is 2 frames later
    send({ v: 1, type: 'close' }); sent = []
    await settle()
    expect(types()).not.toContain('painted')
    expect(v.isConnected).toBe(true)
  })
})

describe('goToText (F-050)', () => {
  const relocates = () => sent.filter(m => m.type === 'relocate').map(m => (m as { cfi: string }).cfi)
  const goToText = (needle: string, offset = 10) => send({ v: 1, type: 'goToText', sectionIndex: 2, offset, length: needle.length, needle })
  const probe = () => (window as any).__readerTest.searchHighlight()
  /** Section 2 laid out with an overlayer (as foliate's renderer lists it); its add/remove calls are the outline's. */
  const overlay = (v: FakeView) => {
    const o = { add: vi.fn(), remove: vi.fn() }
    v.renderer.getContents = () => [{ index: 2, doc: document, overlayer: o }]
    return o
  }
  const outlined = (o: { add: any }) => o.add.mock.calls.map((c: any[]) => [c[0], c[1]])

  it('a hit goes to its range with one relocate and gets the temporary highlight', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    expect(v.getCFI.mock.calls[0][0]).toBe(2)
    expect(v.goTo).toHaveBeenCalledWith('cfi-hit:Borodinó')
    expect(relocates()).toEqual(['cfi-hit:Borodinó'])
    expect(outlined(o)).toEqual([['foliate-search:cfi-hit:Borodinó', 'range-in-doc:cfi-hit:Borodinó']])
    expect(v.addAnnotation).not.toHaveBeenCalled() // not an annotation: those are keyed by their CFI (C-132 (2))
    expect(probe()).toBe('cfi-hit:Borodinó')
    expect(sent.some(m => m.type === 'error')).toBe(false)
  })

  it('an unresolvable needle goes to the section start and reports hit_not_found', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    const o = overlay(v)
    goToText('zygote'); await settle()
    expect(v.renderer.goTo).toHaveBeenCalledWith({ index: 2, anchor: 0 })
    expect(v.goTo).not.toHaveBeenCalled()
    expect(o.add).not.toHaveBeenCalled()
    expect(types()).toEqual(['relocate', 'error', 'painted'])
    expect(sent[1]).toMatchObject({ sessionId: 's1', kind: 'hit_not_found' })
    expect(probe()).toBeNull()
  })

  it('a jump that throws is a hit not found: section start, no highlight, hit_not_found', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    v.goTo.mockRejectedValueOnce(new Error('boom'))
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    expect(v.renderer.goTo).toHaveBeenCalledWith({ index: 2, anchor: 0 })
    expect(o.add).not.toHaveBeenCalled()
    expect(probe()).toBeNull()
    expect(sent.some(m => m.type === 'error' && (m as any).kind === 'hit_not_found')).toBe(true)
  })

  it('a section without a document is not found too', async () => {
    open('s1', null); await settle()
    sent = []
    send({ v: 1, type: 'goToText', sectionIndex: 1, offset: 0, length: 1, needle: 'a' }); await settle()
    expect(types()).toEqual(['relocate', 'error', 'painted'])
  })

  it('only one search highlight: a new hit and clearSearchHighlight remove the previous one', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    goToText('battle', 0); await settle()
    expect(o.remove).toHaveBeenCalledWith('foliate-search:cfi-hit:Borodinó')
    expect(probe()).toBe('cfi-hit:Battle')
    send({ v: 1, type: 'clearSearchHighlight' }); await settle()
    expect(o.remove).toHaveBeenLastCalledWith('foliate-search:cfi-hit:Battle')
    expect(probe()).toBeNull()
    expect(v.deleteAnnotation).not.toHaveBeenCalled()
  })

  it('a user highlight on exactly the hit range is drawn as a highlight while the outline shows, both kept (C-132 (2), F-061)', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    send({ v: 1, type: 'addAnnotation', sessionId: 's1', id: 'h1', cfi: 'cfi-hit:Borodinó', color: 'green', style: 'highlight' }); await settle()
    expect(v.addAnnotation).toHaveBeenCalledWith(expect.objectContaining({ value: 'cfi-hit:Borodinó' }))
    // foliate asks how to draw the annotation: as the user's highlight, even though it is the hit's CFI
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'cfi-hit:Borodinó' } } }))
    const { Overlayer } = await import('../vendor/foliate-js/overlayer.js')
    expect(draw).toHaveBeenCalledTimes(1)
    expect(draw.mock.calls[0][1]).not.toMatchObject({ width: 2, radius: 3 }) // a fill, not the outline
    expect(draw.mock.calls[0][0]).not.toBe(Overlayer.outline)
    await settle()
    // the outline, under its own key, is drawn again on top of it
    expect(outlined(o).at(-1)).toEqual(['foliate-search:cfi-hit:Borodinó', 'range-in-doc:cfi-hit:Borodinó'])
    // clearing the search takes only the outline: the highlight is not deleted
    send({ v: 1, type: 'clearSearchHighlight' }); await settle()
    expect(o.remove).toHaveBeenLastCalledWith('foliate-search:cfi-hit:Borodinó')
    expect(v.deleteAnnotation).not.toHaveBeenCalled()
    expect(probe()).toBeNull()
  })

  it('draws the highlight again when its section gets an overlayer again, and only then', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    o.add.mockClear()
    v.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 1 } })); await settle()
    expect(o.add).not.toHaveBeenCalled()
    v.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 2 } })); await settle()
    expect(outlined(o)).toEqual([['foliate-search:cfi-hit:Borodinó', 'range-in-doc:cfi-hit:Borodinó']])
  })

  it('draws the search outline in the search colour, and no annotation for unknown values', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'other' } } }))
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'cfi-hit:Borodinó' } } }))
    expect(draw).not.toHaveBeenCalled() // the hit is not an annotation
    const { Overlayer } = await import('../vendor/foliate-js/overlayer.js')
    // An outline, so a hit never looks like a user highlight (the user's orange is a fill), on every theme.
    const [, , fn, opts] = o.add.mock.calls[0]
    expect(opts).toEqual({ color: '#ff9800', width: 2, radius: 3 })
    const outline = Overlayer.outline([] as unknown as DOMRectList, opts), el = fn([], opts) as Element
    expect(el.getAttribute('data-er-id')).toBe('er-search') // found by __readerTest.annotation('er-search')
    el.removeAttribute('data-er-id')
    expect(el.outerHTML).toBe(outline.outerHTML)
  })

  it('a hit whose CFI does not resolve is treated as not found', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    v.getCFI.mockReturnValue('epubcfi(/6/2!/4/2)')
    ;(v as any).book = { resolveCFI: () => null, sections: [{}, {}, {}] }
    goToText('borodino', 11); await settle()
    expect(v.renderer.goTo).toHaveBeenCalledWith({ index: 2, anchor: 0 })
    expect(types()).toEqual(['relocate', 'error', 'painted'])
    expect(v.addAnnotation).not.toHaveBeenCalled()
    expect(probe()).toBeNull()
  })

  it('close removes the highlight', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const o = overlay(v)
    goToText('borodino', 11); await settle()
    send({ v: 1, type: 'close' })
    expect(o.remove).toHaveBeenCalledWith('foliate-search:cfi-hit:Borodinó')
  })
})

describe('swipes (F-032, C-026)', () => {
  const swipe = (v: FakeView, dx: number, dy = 0, dt = 150) => v.renderer.dispatchEvent(new CustomEvent('swipe', { detail: { dx, dy, dt } }))
  const DEFAULTS = { fontScale: 1, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'light', flow: 'paginated' } as const

  it('the paginator hands its swipes to the host (no native drag turn)', async () => {
    open('s1', null); await settle()
    expect(FakeView.all[0].renderer.hasAttribute('host-swipe')).toBe(true)
  })

  it('a fixed-layout book turns pages by swipe too (foliate-fxl reports none; the host recognises them)', async () => {
    FakeView.fxl = true
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const touch = (type: string, x: number, t: number) => {
      const e = new Event(type) as any
      Object.defineProperty(e, 'changedTouches', { value: [{ screenX: x, screenY: 300 }] })
      Object.defineProperty(e, 'touches', { value: type === 'touchend' ? [] : [{ screenX: x, screenY: 300 }] })
      Object.defineProperty(e, 'timeStamp', { value: t })
      v.renderer.dispatchEvent(e)
    }
    touch('touchstart', 300, 1000); touch('touchend', 100, 1150); await settle()
    expect(v.turnsMade).toEqual(['next'])
  })

  it('vertical-rl sections are paged right-to-left: the paginator gets vertical-pages (F-081)', async () => {
    open('s1', null); await settle()
    expect(FakeView.all[0].renderer.hasAttribute('vertical-pages')).toBe(true)
  })

  it('one swipe toward the left is one next', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    swipe(v, -200); await settle()
    expect(v.turnsMade).toEqual(['next'])
    swipe(v, 200); await settle()
    expect(v.turnsMade).toEqual(['next', 'prev'])
  })

  it('a second and third swipe during a running turn are queued, not lost', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    swipe(v, -200); swipe(v, -200); swipe(v, -200); await settle()
    expect(v.turnsMade).toEqual(['next', 'next', 'next'])
  })

  it('no swipe is lost, however many are waiting (C-094); only bridge turns are capped', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    for (let i = 0; i < 6; i++) swipe(v, -200)
    await settle()
    expect(v.turnsMade).toHaveLength(6)
  })

  it('a queued turn waits for the drag that holds the page (C-094)', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    let release!: () => void
    v.renderer.dragging = new Promise<void>(r => { release = () => { v.renderer.dragging = null; r() } })
    send({ v: 1, type: 'next' }); await settle()
    expect(v.turnsMade).toEqual([])
    release(); await settle()
    expect(v.turnsMade).toEqual(['next'])
  })

  it('the page follows a drag only with nothing queued, and with the swipe direction agreeing with the pages (C-094)', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    const { ready } = v.renderer.dragHost
    expect(ready(false, false)).toBe(true)
    expect(ready(true, false)).toBe(false) // forced or book direction against right-to-left pages
    expect(ready(true, true)).toBe(true)
    swipe(v, -200) // a turn running: a new gesture is reported, not followed
    expect(ready(false, false)).toBe(false)
    await settle()
    expect(ready(false, false)).toBe(true)
  })

  it('a swipe before the first layout settled waits for it', async () => {
    let releaseInit!: () => void
    FakeView.initHook = (v, loc) => new Promise<void>(r => { releaseInit = () => { v.relocateTo(loc ?? 'cfi-start'); r() } })
    open('s1', null); await settle()
    const v = FakeView.all[0]
    swipe(v, -200); await settle()
    expect(v.turnsMade).toEqual([])
    releaseInit(); await settle()
    expect(v.turnsMade).toEqual(['next'])
  })

  it('a tap-sized movement or a vertical swipe turns nothing', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    swipe(v, -5, 2); swipe(v, 0, -200); await settle()
    expect(v.turnsMade).toEqual([])
  })

  it('auto follows an rtl book: finger moving right is next', async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), dir: 'rtl' }))
    open('s1', null); await settle()
    const v = FakeView.all[0]
    swipe(v, 200); await settle()
    expect(v.turnsMade).toEqual(['next'])
  })

  it('a forced direction applies from open and changes live', async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), dir: 'rtl' }))
    send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'm' }, settings: { ...DEFAULTS, swipeDirection: 'ltr', pageAnimation: 'slide' } })
    await settle()
    const v = FakeView.all[0]
    swipe(v, -200); await settle()
    expect(v.turnsMade).toEqual(['next'])
    send({ v: 1, type: 'setSettings', settings: { ...DEFAULTS, swipeDirection: 'rtl', pageAnimation: 'slide' } })
    swipe(v, -200); await settle()
    expect(v.turnsMade).toEqual(['next', 'prev'])
  })

  describe('in scroll mode, One at a time (C-093): a swipe changes chapter', () => {
    const ONE = { ...DEFAULTS, flow: 'scrolled', chapters: 'one-at-a-time', pageAnimation: 'slide' } as const
    const opened = async () => {
      send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'm' }, settings: ONE })
      await settle()
      const v = FakeView.all[0]
      const made: number[] = []
      v.renderer.turnChapter = vi.fn(async (d: number) => { await tick(); made.push(d) })
      return { v, made }
    }

    it('forward and back go through the chapter turn, not the scroll-by-a-screen turn', async () => {
      const { v, made } = await opened()
      swipe(v, -200); await settle()
      swipe(v, 200); await settle()
      expect(made).toEqual([1, -1])
      expect(v.turnsMade).toEqual([])
    })

    it('follows the reading direction: in an rtl book a finger moving right is forward', async () => {
      h.epubInit.mockImplementation(async () => ({ ...book(), dir: 'rtl' }))
      const { v, made } = await opened()
      swipe(v, 200); await settle()
      expect(made).toEqual([1])
    })

    it('a short slow drag changes nothing', async () => {
      const { v, made } = await opened()
      swipe(v, -30, 0, 800); await settle()
      expect(made).toEqual([])
    })

    it('swipes during a running chapter turn queue up and none is lost (C-094)', async () => {
      const { v, made } = await opened()
      for (let i = 0; i < 6; i++) swipe(v, -200)
      await settle()
      expect(made).toHaveLength(6)
    })

    it('not while text is selected (the gesture was a selection drag)', async () => {
      const { v, made } = await opened()
      v.renderer.getContents = () => [{ doc: { getSelection: () => ({ isCollapsed: false }) } }]
      swipe(v, -200); await settle()
      expect(made).toEqual([])
    })
  })

  it('swipes of a closed book are dropped', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]
    send({ v: 1, type: 'close' })
    swipe(v, -200); await settle()
    expect(v.turnsMade).toEqual([])
  })
})

describe('page animation (F-032)', () => {
  const DEFAULTS = { fontScale: 1, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'light', flow: 'paginated' } as const

  it('slide by default, none from open, switched live', async () => {
    open('s1', null); await settle()
    const r = FakeView.all[0].renderer
    expect(r.hasAttribute('animated')).toBe(true)
    send({ v: 1, type: 'setSettings', settings: { ...DEFAULTS, pageAnimation: 'none' } }); await settle()
    expect(r.hasAttribute('animated')).toBe(false)
    send({ v: 1, type: 'setSettings', settings: { ...DEFAULTS, pageAnimation: 'slide' } }); await settle()
    expect(r.hasAttribute('animated')).toBe(true)
  })

  it('none from the open message', async () => {
    send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'm' }, settings: { ...DEFAULTS, pageAnimation: 'none' } })
    await settle()
    expect(FakeView.all[0].renderer.hasAttribute('animated')).toBe(false)
  })
})

describe('links, history, footnotes (F-042, F-043, F-044)', () => {
  const OPS = 'http://www.idpf.org/2007/ops'
  const xhtml = (body: string) => new DOMParser().parseFromString(
    `<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="${OPS}"><head><title>t</title></head><body>${body}</body></html>`,
    'application/xhtml+xml')
  const NOTES = `<h1>Notes</h1><aside epub:type="footnote" id="n5"><p><a href="ch1.xhtml#r5">5.</a> Footnote number 5 text. <a href="https://www.gutenberg.org/">site</a></p></aside>`
  const CH1 = `<p>Text<a epub:type="noteref" href="notes.xhtml#n5" id="r5">5</a>. See <a href="ch2.xhtml#target">the target</a>.</p>`
  /** Spine: 0 ch1, 1 ch2, 2 notes; hrefs resolve like foliate's (book paths, `#id` anchors). */
  const linkBook = () => ({
    ...book(),
    sections: [
      { id: 'c1', createDocument: async () => xhtml(CH1), resolveHref: (h: string) => (/^\w+:/.test(h) ? h : `OEBPS/${h}`) },
      { id: 'c2', createDocument: async () => xhtml('<p id="target">Target</p>'), resolveHref: (h: string) => `OEBPS/${h}` },
      { id: 'n', createDocument: async () => xhtml(NOTES), resolveHref: (h: string) => (/^\w+:/.test(h) ? h : `OEBPS/${h}`) },
    ],
    resolveHref: (href: string) => {
      const [path, hash] = href.split('#')
      const index = ['OEBPS/ch1.xhtml', 'OEBPS/ch2.xhtml', 'OEBPS/notes.xhtml'].indexOf(path)
      if (index < 0) return null
      return { index, anchor: hash ? (d: Document) => d.getElementById(hash) : () => 0 }
    },
  })
  const ch1 = xhtml(CH1)
  const link = (v: FakeView, a: Element, href: string) => {
    const e = new CustomEvent('link', { detail: { a, href }, cancelable: true })
    v.dispatchEvent(e)
    return e
  }
  const external = (v: FakeView, href_: string) => {
    const e = new CustomEvent('external-link', { detail: { a: null, href_ }, cancelable: true })
    v.dispatchEvent(e)
    return e
  }
  const without = (t: string) => sent.filter(m => m.type !== t && m.type !== 'painted')
  const popup = () => document.getElementById('er-footnote')
  const panel = () => popup()?.querySelector('[role="dialog"]') as HTMLElement | null
  const opened = async () => { h.epubInit.mockImplementation(async () => linkBook()); open('s1', 'cfi-origin'); await settle(); sent = [] }

  it('a followed link pushes the exact origin, goes there through foliate, and says history depth 1', async () => {
    await opened()
    const v = FakeView.all[0]
    const e = link(v, ch1.querySelectorAll('a')[1], 'OEBPS/ch2.xhtml#target'); await settle()
    expect(e.defaultPrevented).toBe(true) // foliate's own navigation is not used
    expect(without('relocate')).toEqual([{ v: 1, type: 'history', sessionId: 's1', depth: 1, entries: ['cfi-origin'] }])
    expect(v.goTo).toHaveBeenCalledWith('OEBPS/ch2.xhtml#target')
    expect(sent.filter(m => m.type === 'relocate').map(m => (m as { cfi: string }).cfi)).toEqual(['OEBPS/ch2.xhtml#target'])
  })

  it('back returns to the origin location and walks the history; an empty history moves nothing', async () => {
    await opened()
    const v = FakeView.all[0]
    link(v, ch1.querySelectorAll('a')[1], 'OEBPS/ch2.xhtml#target'); await settle()
    v.relocateTo('cfi-later') // a page turn after the jump
    link(v, ch1.querySelectorAll('a')[1], 'OEBPS/ch2.xhtml#target'); await settle()
    sent = []
    send({ v: 1, type: 'back' }); await settle()
    expect(sent.filter(m => m.type !== 'painted')).toEqual([
      { v: 1, type: 'history', sessionId: 's1', depth: 1, entries: ['cfi-origin'] },
      expect.objectContaining({ type: 'relocate', cfi: 'cfi-later' }),
    ])
    sent = []
    send({ v: 1, type: 'back' }); await settle()
    expect(sent.filter(m => m.type !== 'painted').map(m => (m as any).cfi ?? (m as any).depth)).toEqual([0, 'cfi-origin'])
    sent = []; v.goTo.mockClear()
    send({ v: 1, type: 'back' }); await settle()
    expect(without('x')).toEqual([{ v: 1, type: 'history', sessionId: 's1', depth: 0, entries: [] }])
    expect(v.goTo).not.toHaveBeenCalled()
  })

  it('C-132 (7): an open with the tab\'s history starts with it, and back walks it', async () => {
    h.epubInit.mockImplementation(async () => linkBook())
    open('s1', 'cfi-here', ['cfi-a', 'cfi-b']); await settle(); sent = []
    const v = FakeView.all[0]
    expect(types()).not.toContain('history') // the app knows the depth it handed over
    send({ v: 1, type: 'back' }); await settle()
    expect(sent.filter(m => m.type !== 'painted')).toEqual([
      { v: 1, type: 'history', sessionId: 's1', depth: 1, entries: ['cfi-a'] },
      expect.objectContaining({ type: 'relocate', cfi: 'cfi-b' }),
    ])
    sent = []
    link(v, ch1.querySelectorAll('a')[1], 'OEBPS/ch2.xhtml#target'); await settle()
    expect(without('relocate')).toEqual([{ v: 1, type: 'history', sessionId: 's1', depth: 2, entries: ['cfi-a', 'cfi-b'] }])
    // a new open without one starts empty
    send({ v: 1, type: 'close' }); open('s2', null); await settle(); sent = []
    send({ v: 1, type: 'back' }); await settle()
    expect(without('x')).toEqual([{ v: 1, type: 'history', sessionId: 's2', depth: 0, entries: [] }])
  })

  it('TOC jumps do not create history entries, and a new open starts with none', async () => {
    await opened()
    const v = FakeView.all[0]
    send({ v: 1, type: 'goTo', target: 'c2.xhtml' }); await settle()
    expect(types()).not.toContain('history')
    link(v, ch1.querySelectorAll('a')[1], 'OEBPS/ch2.xhtml#target'); await settle()
    send({ v: 1, type: 'close' }); open('s2', null); await settle(); sent = []
    send({ v: 1, type: 'back' }); await settle()
    expect(without('x')).toEqual([{ v: 1, type: 'history', sessionId: 's2', depth: 0, entries: [] }])
  })

  it('a note reference opens the popup with the note text instead of navigating', async () => {
    await opened()
    const v = FakeView.all[0]
    v.goTo.mockClear()
    const e = link(v, ch1.querySelector('a')!, 'OEBPS/notes.xhtml#n5'); await settle()
    expect(e.defaultPrevented).toBe(true)
    expect(without('x')).toEqual([{ v: 1, type: 'footnote', sessionId: 's1', open: true }])
    expect(panel()?.textContent).toContain('Footnote number 5 text.')
    expect(panel()?.querySelector('script, [onclick], [href]')).toBeNull()
    expect(v.goTo).not.toHaveBeenCalled()
    expect((window as any).__readerTest.footnote()).toContain('Footnote number 5')
  })

  it('a plain link to an element marked as a note in a loaded section opens the popup too', async () => {
    await opened()
    const v = FakeView.all[0]
    v.renderer.getContents = () => [{ index: 0, doc: xhtml(CH1) }, { index: 2, doc: xhtml(NOTES) }]
    const a = xhtml('<p><a href="notes.xhtml#n5">see note</a></p>').querySelector('a')!
    link(v, a, 'OEBPS/notes.xhtml#n5'); await settle()
    expect(panel()?.textContent).toContain('Footnote number 5')
  })

  it('a tap outside the popup closes it and tells the app; a tap inside does not', async () => {
    await opened()
    link(FakeView.all[0], ch1.querySelector('a')!, 'OEBPS/notes.xhtml#n5'); await settle(); sent = []
    panel()!.querySelector('p')!.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    expect(popup()).not.toBeNull()
    popup()!.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    expect(popup()).toBeNull()
    expect(without('x')).toEqual([{ v: 1, type: 'footnote', sessionId: 's1', open: false }])
  })

  it('closeFootnote closes it (Back in the app)', async () => {
    await opened()
    link(FakeView.all[0], ch1.querySelector('a')!, 'OEBPS/notes.xhtml#n5'); await settle(); sent = []
    send({ v: 1, type: 'closeFootnote' }); await settle()
    expect(popup()).toBeNull()
    expect(without('x')).toEqual([{ v: 1, type: 'footnote', sessionId: 's1', open: false }])
  })

  it('an internal link in the note closes the popup and navigates with history; an external one asks the app', async () => {
    await opened()
    const v = FakeView.all[0]
    link(v, ch1.querySelector('a')!, 'OEBPS/notes.xhtml#n5'); await settle(); sent = []
    const [back, site] = [...panel()!.querySelectorAll('a')]
    site.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }))
    expect(without('x')).toEqual([{ v: 1, type: 'externalLink', sessionId: 's1', href: 'https://www.gutenberg.org/' }])
    expect(popup()).not.toBeNull()
    sent = []
    back.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true })); await settle()
    expect(popup()).toBeNull()
    expect(without('relocate')).toEqual([
      { v: 1, type: 'footnote', sessionId: 's1', open: false },
      { v: 1, type: 'history', sessionId: 's1', depth: 1, entries: ['cfi-origin'] },
    ])
    expect(v.goTo).toHaveBeenCalledWith('OEBPS/ch1.xhtml#r5')
  })

  it('external links go to the app; unsafe schemes are dropped; the view never opens a window', async () => {
    await opened()
    const v = FakeView.all[0]
    const e = external(v, 'https://www.gutenberg.org/')
    expect(e.defaultPrevented).toBe(true)
    for (const bad of ['javascript:alert(1)', 'file:///etc/hosts', 'content://x', 'intent://x#Intent;end']) expect(external(v, bad).defaultPrevented).toBe(true)
    await settle()
    expect(without('x')).toEqual([{ v: 1, type: 'externalLink', sessionId: 's1', href: 'https://www.gutenberg.org/' }])
  })

  it('close removes an open popup', async () => {
    await opened()
    link(FakeView.all[0], ch1.querySelector('a')!, 'OEBPS/notes.xhtml#n5'); await settle()
    send({ v: 1, type: 'close' })
    expect(popup()).toBeNull()
  })
})

describe('bookmarks on the visible page (F-041)', () => {
  const PAGE = 'epubcfi(/6/4!/4,/2/1:0,/6/1:5)'
  const HERE = 'epubcfi(/6/4!/4/2/1:10)'
  const ELSEWHERE = 'epubcfi(/6/8!/4/6/1:0)'
  const setBookmarks = (cfis: string[]) => send({ v: 1, type: 'setBookmarks', sessionId: 's1', cfis })

  it('answers setBookmarks with the ones on the page now showing, and puts them on every later relocate', async () => {
    open('s1'); await settle(); FakeView.all[0].relocateTo(PAGE); await settle()
    sent = []
    setBookmarks([HERE, ELSEWHERE]); await settle()
    expect(sent).toEqual([{ v: 1, type: 'pageBookmarks', sessionId: 's1', cfis: [HERE] }])
    sent = []
    FakeView.all[0].relocateTo(PAGE); await settle()
    expect(sent.find(m => m.type === 'relocate')).toMatchObject({ bookmarks: [HERE] })
    sent = []
    FakeView.all[0].relocateTo('epubcfi(/6/6!/4/2/1:0)'); await settle() // another page
    const r = sent.find(m => m.type === 'relocate') as Record<string, unknown>
    expect(r.bookmarks).toBeUndefined()
  })

  it('an empty list clears the marks; a stale session id is ignored; a new open forgets the list', async () => {
    open('s1'); await settle(); FakeView.all[0].relocateTo(PAGE); await settle()
    setBookmarks([HERE]); await settle(); sent = []
    setBookmarks([]); await settle()
    expect(sent).toEqual([{ v: 1, type: 'pageBookmarks', sessionId: 's1', cfis: [] }])
    sent = []
    send({ v: 1, type: 'setBookmarks', sessionId: 'other', cfis: [HERE] }); await settle()
    expect(sent).toEqual([])
    setBookmarks([HERE]); await settle()
    send({ v: 1, type: 'close' }); open('s1', PAGE); await settle(); FakeView.all[0].relocateTo(PAGE); await settle()
    const rel = sent.filter(m => m.type === 'relocate').pop() as Record<string, unknown>
    expect(rel.bookmarks).toBeUndefined()
  })
})

describe('selection and annotations (F-060)', () => {
  /** A section document with a browsing context (Selection works), loaded into the view like foliate does. */
  const section = (v: FakeView, index: number, body: string) => {
    const f = document.createElement('iframe'); document.body.append(f)
    const d = f.contentDocument!; d.body.innerHTML = body
    const prev = v.renderer.getContents
    const list = [...(prev?.() ?? []), { index, doc: d }]
    v.renderer.getContents = () => list
    v.dispatchEvent(new CustomEvent('load', { detail: { doc: d, index } }))
    return d
  }
  const selectIn = (d: Document, start: number, end: number) => {
    const t = d.querySelector('p')!.firstChild!
    const r = d.createRange(); r.setStart(t, start); r.setEnd(t, end)
    d.getSelection()!.removeAllRanges(); d.getSelection()!.addRange(r)
    d.dispatchEvent(new Event('selectionchange'))
  }
  const wait = (ms: number) => vi.advanceTimersByTimeAsync(ms)
  /** What a draw-annotation call draws: the annotation id it is tagged with, fill (highlight) or underline, options. */
  const look = ([f, o]: any[]) => {
    const g = f([{ left: 0, top: 0, right: 10, bottom: 10, width: 10, height: 10 }], o) as SVGElement
    return [g.getAttribute('data-er-id'), g.style.opacity ? 'highlight' : 'underline', o]
  }
  const ofType = <T extends FromWeb['type']>(t: T) => sent.filter(m => m.type === t) as Extract<FromWeb, { type: T }>[]
  const opened = async () => { open('s1', null); await settle(); sent = []; return FakeView.all[0] }

  it('a settled selection is sent with its exact text, range CFI and section; a collapse sends cleared', async () => {
    const v = await opened()
    const d = section(v, 2, '<p>The quick brown fox</p>')
    selectIn(d, 4, 10)
    expect(ofType('selection')).toEqual([]) // debounced
    await wait(200)
    expect(ofType('selection')).toEqual([{ v: 1, type: 'selection', sessionId: 's1', text: 'quick ', cfi: 'cfi-hit:quick ', sectionIndex: 2 }])
    d.getSelection()!.removeAllRanges(); d.dispatchEvent(new Event('selectionchange'))
    await wait(200)
    expect(ofType('selection')[1]).toEqual({ v: 1, type: 'selection', sessionId: 's1', text: '', cfi: null, sectionIndex: -1 })
  })

  it('clearSelection removes the selection in every loaded section and reports it cleared', async () => {
    const v = await opened()
    const d = section(v, 1, '<p>Some words here</p>')
    selectIn(d, 0, 4); await wait(200)
    send({ v: 1, type: 'clearSelection' })
    expect(d.getSelection()!.isCollapsed).toBe(true)
    await wait(200)
    expect(ofType('selection').map(m => m.cfi)).toEqual(['cfi-hit:Some', null])
  })

  it('a tap that dismisses a selection is not a tap for the app (no controls, no turn)', async () => {
    const v = await opened()
    const d = section(v, 1, '<p>Some words here</p>')
    selectIn(d, 0, 4)
    d.dispatchEvent(new Event('pointerdown'))
    d.getSelection()!.removeAllRanges() // the browser collapses it before the click arrives
    d.body.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 10 }))
    expect(ofType('tap')).toEqual([])
    d.dispatchEvent(new Event('pointerdown'))
    d.body.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 10 }))
    expect(ofType('tap').length).toBe(1) // the next tap, without a selection, is one
  })

  it('addAnnotation draws a highlight or an underline in its colour; other sessions are ignored', async () => {
    const { Overlayer } = await import('../vendor/foliate-js/overlayer.js')
    const v = await opened()
    send({ v: 1, type: 'addAnnotation', sessionId: 'other', id: 'x', cfi: 'cfi-x', color: 'green', style: 'highlight' })
    expect(v.addAnnotation).not.toHaveBeenCalled()
    send({ v: 1, type: 'addAnnotation', sessionId: 's1', id: 'a1', cfi: 'cfi-a', color: 'green', style: 'highlight' })
    send({ v: 1, type: 'addAnnotation', sessionId: 's1', id: 'a2', cfi: 'cfi-b', color: 'blue', style: 'underline' })
    await settle()
    expect(v.addAnnotation).toHaveBeenCalledWith({ value: 'cfi-a' })
    expect(v.addAnnotation).toHaveBeenCalledWith({ value: 'cfi-b' })
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'cfi-a' } } }))
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'cfi-b' } } }))
    expect(draw.mock.calls.map(look)).toEqual([['a1', 'highlight', { color: '#66bb6a' }], ['a2', 'underline', { color: '#42a5f5', width: 2 }]])
    expect(draw.mock.calls[0][0]).not.toBe(Overlayer.highlight) // tagged with the id (test probes find its drawing)
  })

  it('the same id again changes the drawing; annotations are drawn again on a new overlayer and dropped on close', async () => {
    const v = await opened()
    v.addAnnotation.mockImplementation(async () => ({ index: 3 }))
    send({ v: 1, type: 'addAnnotation', sessionId: 's1', id: 'a1', cfi: 'cfi-a', color: 'green', style: 'highlight' }); await settle()
    send({ v: 1, type: 'addAnnotation', sessionId: 's1', id: 'a1', cfi: 'cfi-a', color: 'pink', style: 'highlight' }); await settle()
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'cfi-a' } } }))
    expect(draw.mock.calls[0][1]).toEqual({ color: '#f06292' })
    v.addAnnotation.mockClear()
    v.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 1 } }))
    expect(v.addAnnotation).not.toHaveBeenCalled()
    v.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 3 } }))
    expect(v.addAnnotation).toHaveBeenCalledWith({ value: 'cfi-a' })
    send({ v: 1, type: 'close' })
    open('s1', null); await settle()
    draw.mockClear()
    FakeView.all[0].dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 'cfi-a' } } }))
    expect(draw).not.toHaveBeenCalled()
  })
  // F-061: the book's annotations, drawn lazily per section; test CFIs "s<index>:<rest>" resolve to that section.
  const annotated = async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), resolveCFI: (c: string) => ({ index: Number(/^s(\d+):/.exec(c)?.[1] ?? -1) }) }))
    return opened()
  }
  const items = (...l: [string, string, string?, ('highlight' | 'underline')?][]) =>
    l.map(([id, cfi, color = 'yellow', style = 'highlight']) => ({ id, cfi, color, style }))
  const setAnnotations = (sessionId: string, l: ReturnType<typeof items>) => send({ v: 1, type: 'setAnnotations', sessionId, items: l })
  const values = (f: ReturnType<typeof vi.fn>) => f.mock.calls.map(c => (c[0] as { value: string }).value)
  const fakeRange = (d: Document, rects: { left: number; top: number; right: number; bottom: number }[]) =>
    ({ startContainer: d.body, getClientRects: () => rects }) as unknown as Range

  it('setAnnotations draws the loaded sections now and the others when their overlayer is made; other sessions are ignored', async () => {
    const v = await annotated()
    section(v, 1, '<p>One</p>')
    setAnnotations('other', items(['x', 's1:x']))
    setAnnotations('s1', items(['a', 's1:a', 'green'], ['b', 's2:b', 'blue', 'underline']))
    await settle()
    expect(values(v.addAnnotation)).toEqual(['s1:a']) // section 2 is not loaded: nothing resolved or drawn for it yet
    v.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 2 } }))
    expect(values(v.addAnnotation)).toEqual(['s1:a', 's2:b'])
    const { Overlayer } = await import('../vendor/foliate-js/overlayer.js')
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 's2:b' } } }))
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 's1:x' } } }))
    expect(draw.mock.calls.map(look)).toEqual([['b', 'underline', { color: '#42a5f5', width: 2 }]])
  })

  it('setAnnotations again changes only what changed: recoloured drawn again, removed erased, unchanged left alone', async () => {
    const v = await annotated()
    section(v, 1, '<p>One</p>')
    setAnnotations('s1', items(['a', 's1:a'], ['b', 's1:b'], ['c', 's1:c'])); await settle()
    v.addAnnotation.mockClear()
    setAnnotations('s1', items(['a', 's1:a', 'pink'], ['c', 's1:c'])); await settle()
    expect(values(v.addAnnotation)).toEqual(['s1:a'])
    expect(values(v.deleteAnnotation)).toEqual(['s1:b'])
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 's1:a' } } }))
    expect(draw.mock.calls[0][1]).toEqual({ color: '#f06292' })
  })

  it('removeAnnotation erases it from foliate before anything else is drawn, and it is never drawn again', async () => {
    const v = await annotated()
    section(v, 1, '<p>One</p>')
    setAnnotations('s1', items(['a', 's1:a'], ['b', 's1:b'])); await settle()
    send({ v: 1, type: 'removeAnnotation', sessionId: 'other', id: 'a' })
    send({ v: 1, type: 'removeAnnotation', sessionId: 's1', id: 'a' }); await settle()
    expect(values(v.deleteAnnotation)).toEqual(['s1:a'])
    v.addAnnotation.mockClear()
    v.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 1 } }))
    expect(values(v.addAnnotation)).toEqual(['s1:b'])
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 's1:a' } } }))
    expect(draw).not.toHaveBeenCalled()
  })

  it('a tap on an annotation is annotationTapped, not a tap; elsewhere it is a tap; a link inside it stays a link', async () => {
    const v = await annotated()
    const d = section(v, 1, '<p>Some <a href="#n">note</a> words</p>')
    setAnnotations('s1', items(['a', 's1:a'], ['b', 's1:b'])); await settle()
    const draw = vi.fn()
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 's1:a' }, doc: d, range: fakeRange(d, [{ left: 0, top: 0, right: 100, bottom: 20 }]) } }))
    v.dispatchEvent(new CustomEvent('draw-annotation', { detail: { draw, annotation: { value: 's1:b' }, doc: d, range: fakeRange(d, [{ left: 0, top: 40, right: 100, bottom: 60 }]) } }))
    d.body.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 50 }))
    expect(ofType('annotationTapped')).toEqual([{ v: 1, type: 'annotationTapped', sessionId: 's1', id: 'b' }])
    expect(ofType('tap')).toEqual([])
    d.body.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 30 }))
    expect(ofType('tap').length).toBe(1)
    d.querySelector('a')!.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 10 }))
    expect(ofType('annotationTapped').length).toBe(1) // the link wins (foliate follows it)
    send({ v: 1, type: 'removeAnnotation', sessionId: 's1', id: 'b' }); await settle()
    d.body.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 50 }))
    expect(ofType('annotationTapped').length).toBe(1)
    expect(ofType('tap').length).toBe(2) // a removed one is plain page again
  })

  it('C-120: a long-press on a large picture is imageLongPressed (entry, alt, size) and takes the context menu; a tap on it stays a tap; small or linked ones are left alone', async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), sections: [{ id: 'a' }, { id: 'OEBPS/text/c1.xhtml' }], hrefOf: (u: string) => (u === 'blob:big' ? 'OEBPS/img/big.jpg' : undefined) }))
    const v = await opened()
    const d = section(v, 1, '<p id="words">Text <img id="small" src="blob:icon"> more</p><img id="big" src="blob:big" alt="Harbour"><a href="#x"><img id="linked" src="blob:big"></a>')
    const box = (id: string, w: number, h: number) => { d.getElementById(id)!.getBoundingClientRect = () => ({ width: w, height: h }) as DOMRect }
    box('small', 16, 16); box('big', 320, 200); box('linked', 320, 200)
    const press = (id: string) => { const e = new MouseEvent('contextmenu', { bubbles: true, cancelable: true }); d.getElementById(id)!.dispatchEvent(e); return e }
    expect(press('big').defaultPrevented).toBe(true) // no selection, no menu
    expect(ofType('imageLongPressed')).toEqual([{ v: 1, type: 'imageLongPressed', sessionId: 's1', path: 'OEBPS/img/big.jpg', alt: 'Harbour', width: 320, height: 200 }])
    for (const id of ['small', 'linked', 'words']) expect(press(id).defaultPrevented).toBe(false) // text: the long-press selects as before
    expect(ofType('imageLongPressed').length).toBe(1)
    d.getElementById('big')!.dispatchEvent(new MouseEvent('click', { bubbles: true, clientX: 10, clientY: 20 }))
    expect(ofType('tap').length).toBe(1) // a tap on a picture turns the page or shows the controls
    expect(ofType('imageLongPressed').length).toBe(1)
  })

  it('a new open starts with no annotations', async () => {
    const v = await annotated()
    section(v, 1, '<p>One</p>')
    setAnnotations('s1', items(['a', 's1:a'])); await settle()
    send({ v: 1, type: 'close' })
    open('s2', null); await settle()
    const w = FakeView.all.at(-1)!
    w.addAnnotation.mockClear()
    w.dispatchEvent(new CustomEvent('create-overlay', { detail: { index: 1 } }))
    expect(w.addAnnotation).not.toHaveBeenCalled()
  })
})

describe('book pages (C-083)', () => {
  const relocates = () => sent.filter(m => m.type === 'relocate') as Extract<FromWeb, { type: 'relocate' }>[]

  it('go to a page start: the first character at or after the offset, one relocate; section start if none', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    send({ v: 1, type: 'goToOffset', sectionIndex: 2, offset: 6 }); await settle() // the space before "of" in "Battle of"
    expect(v.goTo).toHaveBeenCalledWith('cfi-hit:o')
    expect(relocates().map(m => m.cfi)).toEqual(['cfi-hit:o'])
    sent = []
    send({ v: 1, type: 'goToOffset', sectionIndex: 2, offset: 500 }); await settle()
    expect(v.renderer.goTo).toHaveBeenCalledWith({ index: 2, anchor: 0 })
    expect(relocates().length).toBe(1)
  })

  it('relocate carries the visible range as text offsets', async () => {
    open('s1', null); await settle()
    const v = FakeView.all[0]; sent = []
    const d = await doc('<p>Battle of Borodinó began</p>')()
    const t = d.querySelector('p')!.firstChild!
    const range = d.createRange(); range.setStart(t, 10); range.setEnd(t, 18)
    v.lastLocation = { cfi: 'x', fraction: 0.5, section: { current: 2 }, range }
    v.dispatchEvent(new CustomEvent('relocate', { detail: v.lastLocation }))
    expect(relocates()[0]).toMatchObject({ textOffset: 10, textEnd: 18 })
  })

  it('textOffsets answers each CFI with its section and text offset, [-1, -1] when it does not resolve', async () => {
    h.epubInit.mockImplementation(async () => ({
      ...book(),
      resolveCFI: (cfi: string) => cfi === 'bad' ? null : { index: 2, anchor: (d: Document) => { const r = d.createRange(); r.setStart(d.querySelector('p')!.firstChild!, Number(cfi)); return r } },
    }))
    open('s1', null); await settle(); sent = []
    send({ v: 1, type: 'textOffsets', sessionId: 's1', id: 4, cfis: ['10', 'bad', '0'] }); await settle()
    expect(sent).toEqual([{ v: 1, type: 'textOffsets', sessionId: 's1', id: 4, offsets: [[2, 10], [-1, -1], [2, 0]] }])
    sent = []
    send({ v: 1, type: 'textOffsets', sessionId: 'other', id: 5, cfis: ['10'] }); await settle()
    expect(sent).toEqual([])
  })

  it('C-127: rangeText answers the range\'s text, null when it does not resolve', async () => {
    h.epubInit.mockImplementation(async () => ({
      ...book(),
      resolveCFI: (cfi: string) => cfi === 'bad' ? null : {
        index: 2,
        anchor: (d: Document) => { const [a, b] = cfi.split('-').map(Number); const t = d.querySelector('p')!.firstChild!; const r = d.createRange(); r.setStart(t, a); r.setEnd(t, b); return r },
      },
    }))
    open('s1', null); await settle(); sent = []
    send({ v: 1, type: 'rangeText', sessionId: 's1', id: 6, cfi: '2-9' }); await settle()
    send({ v: 1, type: 'rangeText', sessionId: 's1', id: 7, cfi: 'bad' }); await settle()
    expect(sent).toEqual([
      { v: 1, type: 'rangeText', sessionId: 's1', id: 6, text: 'ttle of' }, // section 2's parsed copy: "Battle of Borodinó began"
      { v: 1, type: 'rangeText', sessionId: 's1', id: 7, text: null },
    ])
    sent = []
    send({ v: 1, type: 'rangeText', sessionId: 'other', id: 8, cfi: '2-9' }); await settle()
    expect(sent).toEqual([])
  })
})

// C-085: scroll mode's "Chapters" setting reaches the paginator as its `chapter-stop` attribute, and the One at a time
// controls are labelled with the app's texts and the book's contents.
describe('Reader top inset (C-099)', () => {
  const settings = { fontScale: 1, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'light', flow: 'scrolled', swipeDirection: 'auto', pageAnimation: 'slide' } as const
  const openWith = (s: object) => send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'missing' }, settings: { ...settings, ...s } } as ToWeb)

  it('goes to the paginator with the first layout, before the flow, and follows a change', async () => {
    openWith({ topInset: 28 }); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as HTMLElement
    expect(r.getAttribute('top-inset')).toBe('28')
    const seen: string[] = []; const set = r.setAttribute.bind(r); r.setAttribute = (k: string, v: string) => { seen.push(k); set(k, v) }
    send({ v: 1, type: 'setSettings', settings: { ...settings, flow: 'paginated', topInset: 12 } }); await settle()
    expect(r.getAttribute('top-inset')).toBe('12')
    expect(seen.indexOf('top-inset')).toBeLessThan(seen.indexOf('flow'))
  })

  it('an app that sends none: 0', async () => {
    openWith({}); await settle(); await settle()
    expect((FakeView.all.at(-1)!.renderer as HTMLElement).getAttribute('top-inset')).toBe('0')
  })

  it('a fixed-layout book has no paginator to place it: its whole view stays below the inset', async () => {
    FakeView.fxl = true
    openWith({ topInset: 28 }); await settle(); await settle()
    expect(FakeView.all.at(-1)!.style.top).toBe('28px')
    send({ v: 1, type: 'setSettings', settings: { ...settings, topInset: 0 } }); await settle()
    expect(FakeView.all.at(-1)!.style.top).toBe('')
  })
})

// C-112: no page-number line under the page, so the paginator keeps no bottom band: the text runs down to the app's
// fixed bottom inset. The top band stays.
describe('Reader page bands (C-112)', () => {
  const settings = { fontScale: 1, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'light', swipeDirection: 'auto', pageAnimation: 'slide' } as const
  for (const flow of ['paginated', 'scrolled'] as const) it(`${flow}: no bottom band, the top band kept`, async () => {
    send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'missing' }, settings: { ...settings, flow } } as ToWeb)
    await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as HTMLElement
    expect(r.getAttribute('margin-bottom')).toBe('0px')
    expect(r.getAttribute('margin')).toBe('32px')
  })
})

// C-110 Extra dim: a paint-only change. The paper takes the theme colour scaled, the section frames a brightness filter
// (index.html's ::part(filter) rule reads --er-page-filter); the section documents are not restyled, nothing relayouts.
describe('Reader Extra dim (C-110)', () => {
  const settings = { fontScale: 1, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'warm', flow: 'paginated', swipeDirection: 'auto', pageAnimation: 'slide' } as const
  const openWith = (s: object) => send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'missing' }, settings: { ...settings, ...s } } as ToWeb)

  it('dims the paper and filters the frames, without touching the section documents, and restores them exactly', async () => {
    openWith({}); await settle(); await settle()
    const v = FakeView.all.at(-1)!
    const doc = document.implementation.createHTMLDocument('s')
    v.renderer.getContents = () => [{ index: 0, doc }]
    const body = document.body.style
    expect(body.getPropertyValue('--er-page-filter')).toBe('')
    const before = body.background
    const docAttrs = () => [...doc.documentElement.attributes].map(a => `${a.name}=${a.value}`).join(' ') + doc.documentElement.getAttribute('style')
    send({ v: 1, type: 'setSettings', settings: { ...settings, theme: 'light' } }); await settle()
    send({ v: 1, type: 'setSettings', settings: { ...settings, theme: 'warm' } }); await settle()
    const styled = docAttrs()
    const seen: string[] = []; const set = doc.documentElement.setAttribute.bind(doc.documentElement)
    doc.documentElement.setAttribute = (k: string, x: string) => { seen.push(k); set(k, x) }
    send({ v: 1, type: 'setSettings', settings: { ...settings, dim: 0.5 } }); await settle()
    expect(body.getPropertyValue('--er-page-filter')).toBe('brightness(0.5)')
    expect(body.background).toBe('rgb(122, 117, 106)') // #F4E9D3 x 0.5
    expect((v.renderer as HTMLElement).style.getPropertyValue('--er-edge-fg')).toBe('#1d1711') // #3A2E21 x 0.5
    expect(seen).toEqual([])
    expect(docAttrs()).toBe(styled)
    send({ v: 1, type: 'setSettings', settings: { ...settings, dim: 0.2 } }); await settle()
    expect(body.getPropertyValue('--er-page-filter')).toBe('brightness(0.2)')
    send({ v: 1, type: 'setSettings', settings }); await settle()
    expect(body.getPropertyValue('--er-page-filter')).toBe('')
    expect(body.background).toBe(before)
    expect(seen).toEqual([])
  })
})

describe('Reader chapters (One at a time)', () => {
  const settings = { fontScale: 1, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'light', swipeDirection: 'auto', pageAnimation: 'slide' } as const
  const texts = { missingPart: 'missing', nextChapter: 'Weiter: {title}', previousChapter: 'Zurück: {title}', nextChapterUntitled: 'Weiter', previousChapterUntitled: 'Zurück' }
  const openWith = (s: object, t: object = texts) => send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: t, settings: { ...settings, ...s } } as ToWeb)
  const attrs = (r: HTMLElement) => { const seen: string[] = []; const set = r.setAttribute.bind(r); r.setAttribute = (k: string, v: string) => { seen.push(k); set(k, v) }; return seen }

  it('One at a time sets chapter-stop on the paginator, before the flow (one layout when switching to Scroll)', async () => {
    send({ v: 1, type: 'setSettings', settings: { ...settings, flow: 'paginated', chapters: 'one-at-a-time' } }) // before any open: stored
    openWith({ flow: 'paginated', chapters: 'one-at-a-time' }); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as HTMLElement
    expect(r.hasAttribute('chapter-stop')).toBe(true)
    r.removeAttribute('chapter-stop')
    const seen = attrs(r)
    send({ v: 1, type: 'setSettings', settings: { ...settings, flow: 'scrolled', chapters: 'one-at-a-time' } }); await settle()
    expect(r.getAttribute('flow')).toBe('scrolled')
    expect(seen.indexOf('chapter-stop')).toBeGreaterThanOrEqual(0)
    expect(seen.indexOf('chapter-stop')).toBeLessThan(seen.indexOf('flow'))
  })

  it('Continuous (and an app that sends no chapters) leaves chapter-stop off; switching back removes it', async () => {
    openWith({ flow: 'scrolled' }); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as HTMLElement
    expect(r.hasAttribute('chapter-stop')).toBe(false)
    send({ v: 1, type: 'setSettings', settings: { ...settings, flow: 'scrolled', chapters: 'one-at-a-time' } }); await settle()
    expect(r.hasAttribute('chapter-stop')).toBe(true)
    send({ v: 1, type: 'setSettings', settings: { ...settings, flow: 'scrolled', chapters: 'continuous' } }); await settle()
    expect(r.hasAttribute('chapter-stop')).toBe(false)
  })

  it('the controls name the chapter from the contents with the texts the app sent (untitled without an entry)', async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), toc: [{ label: 'Chapter One', href: 'b' }], resolveHref: (x: string) => ({ index: x === 'b' ? 1 : -1 }) }))
    openWith({ flow: 'scrolled', chapters: 'one-at-a-time' }); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as any
    expect(r.edgeLabel(1, 1)).toBe('Weiter: Chapter One')
    expect(r.edgeLabel(2, 1)).toBe('Weiter: Chapter One') // a section without an entry continues the one before
    expect(r.edgeLabel(0, -1)).toBe('Zurück')
  })

  it('without chapter texts (bench, older app) the English defaults are used', async () => {
    openWith({ flow: 'scrolled', chapters: 'one-at-a-time' }, { missingPart: 'missing' }); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as any
    expect(r.edgeLabel(0, 1)).toBe('Next chapter')
  })
})

// C-085 with M8: parts of a split huge document are one chapter for One at a time (the paginator's chapterSpan).
describe('Reader chapters of a split document', () => {
  it('the open\'s continued sections give the paginator one chapter span over the parts', async () => {
    h.epubInit.mockImplementation(async () => ({ ...book(), sections: [{ id: 'a' }, { id: 'p0' }, { id: 'p1' }, { id: 'p2' }, { id: 'b' }] }))
    send({ v: 1, type: 'open', sessionId: 's1', position: null, texts: { missingPart: 'm' }, continued: [2, 3] } as ToWeb); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as any
    expect(r.chapterSpan(2)).toEqual([1, 3])
    expect(r.chapterSpan(1)).toEqual([1, 3])
    expect(r.chapterSpan(4)).toEqual([4, 4])
    expect(r.chapterSpan(0)).toEqual([0, 0])
  })
  it('without continued sections every section is its own chapter', async () => {
    open('s1'); await settle(); await settle()
    const r = FakeView.all.at(-1)!.renderer as any
    expect(r.chapterSpan(1)).toEqual([1, 1])
  })
})

/**
 * C-108 (c): a layout ready to count is announced with its key; the count runs only when the app asks (screen pages
 * shown, and nothing stored for that key), and stops when the app says so.
 */
describe('screen-page counter', () => {
  const ready = () => counting.filter(m => m.type === 'countReady') as Extract<FromWeb, { type: 'countReady' }>[]
  const counts = (gen: number) => counting.filter(m => m.type === 'pageCounts' && m.gen === gen)
  const setSettings = (fontScale: number) => send({ v: 1, type: 'setSettings', settings: { fontScale, fontFamily: 'publisher', lineHeight: 1.5, marginPercent: 5, align: 'publisher', theme: 'light', flow: 'paginated' } })

  it('announces the first layout after the first page and counts nothing until asked', async () => {
    open('s1', 'cfi-a'); await settle(); await settle()
    await vi.advanceTimersByTimeAsync(500)
    const r = ready()
    expect(r).toHaveLength(1)
    expect(r[0]).toMatchObject({ sessionId: 's1', gen: expect.any(Number), key: expect.any(String) })
    expect(counts(r[0].gen)).toHaveLength(1) // the generation's announcement only: no count started
    send({ v: 1, type: 'countPages', sessionId: 's1', gen: r[0].gen, run: true }); await settle()
    expect(counts(r[0].gen).length).toBeGreaterThan(1) // the count started (its first message)
  })

  it('a layout change announces a new generation with a new key; the same layout again has the same key', async () => {
    open('s1', 'cfi-a'); await settle(); await settle(); await vi.advanceTimersByTimeAsync(500)
    setSettings(1.2); await vi.advanceTimersByTimeAsync(500)
    setSettings(1.0); await vi.advanceTimersByTimeAsync(500)
    const [a, b, c] = ready()
    expect(b.gen).toBeGreaterThan(a.gen)
    expect(b.key).not.toBe(a.key)
    expect(c.key).toBe(a.key)
  })

  it('an old generation is not counted, and run false stops nothing that is not running', async () => {
    open('s1', 'cfi-a'); await settle(); await settle(); await vi.advanceTimersByTimeAsync(500)
    const old = ready()[0].gen
    setSettings(1.2); await vi.advanceTimersByTimeAsync(500)
    const before = counting.length
    send({ v: 1, type: 'countPages', sessionId: 's1', gen: old, run: true }); await settle()
    send({ v: 1, type: 'countPages', sessionId: 's1', gen: old, run: false }); await settle()
    expect(counting.length).toBe(before)
  })
})
