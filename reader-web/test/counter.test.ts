import { describe, expect, it } from 'vitest'
import { BATCH, BATCH_BYTES, batches, boxPages, checkSection, moveBodyEdges, selfCheck, splitSource, planBatch, readingOrder, stratifiedSample } from '../src/reader/counter'

describe('stratifiedSample (S1: 12 sections spread over the book)', () => {
  const linear = Array.from({ length: 368 }, (_, i) => i)
  it('takes 12 distinct sections spread evenly, not the front matter only', () => {
    const s = stratifiedSample(linear, 12)
    expect(s).toHaveLength(12)
    expect(new Set(s).size).toBe(12)
    expect(s[0]).toBeGreaterThan(0)
    expect(s[11]).toBeGreaterThan(330)
    expect([...s].sort((a, b) => a - b)).toEqual(s)
    expect(stratifiedSample(linear, 12)).toEqual(s) // deterministic
  })
  it('a short book is sampled whole', () => {
    expect(stratifiedSample([2, 5, 7], 12)).toEqual([2, 5, 7])
  })
  it('respects non-linear gaps (only linear indexes)', () => {
    const lin = [0, 1, 3, 4, 6, 8, 9, 10, 12, 13, 15, 16, 17, 19, 20]
    expect(stratifiedSample(lin, 12).every(i => lin.includes(i))).toBe(true)
  })
})

describe('batches (C-062: a batch document holds at most BATCH sections and about BATCH_BYTES of markup)', () => {
  const ids = (n: number) => Array.from({ length: n }, (_, i) => i)
  it('small sections: the sample, then BATCH at a time', () => {
    const b = batches(ids(60), 12, () => 10_000)
    expect(b.map(x => x.length)).toEqual([12, BATCH, 60 - 12 - BATCH])
  })
  it('huge parts go a few at a time, never more than BATCH_BYTES per document (one part alone if it is bigger)', () => {
    const b = batches(ids(80), 12, () => 130_000)
    expect(Math.max(...b.map(x => x.length))).toBe(Math.floor(BATCH_BYTES / 130_000))
    expect(b.flat()).toEqual(ids(80))
    expect(batches([0, 1], 0, () => 5 * BATCH_BYTES).map(x => x.length)).toEqual([1, 1])
  })
  it('the sample stays one message (the estimate) but is split into documents by size', () => {
    const b = batches(ids(20), 12, i => (i < 12 ? 200_000 : 1_000))
    expect(b.slice(0, -1).flat()).toEqual(ids(12)) // sample documents first
    expect(b.at(-1)).toEqual(ids(20).slice(12))
  })
  it('an unknown size counts as small', () => {
    expect(batches(ids(30), 0, () => undefined).map(x => x.length)).toEqual([BATCH, 6])
  })
})

describe('readingOrder', () => {
  it('sample first, then every other linear section once, in reading order', () => {
    const linear = Array.from({ length: 30 }, (_, i) => i)
    const sample = stratifiedSample(linear, 12)
    const order = readingOrder(linear, sample)
    expect(order.slice(0, 12)).toEqual(sample)
    expect([...order].sort((a, b) => a - b)).toEqual(linear)
    const rest = order.slice(12)
    expect([...rest].sort((a, b) => a - b)).toEqual(rest)
  })
})

describe('planBatch (S1 risks: only sections the batch box reproduces exactly share a document)', () => {
  it('batches the sections with the most common head style sheets and body attributes; the rest are counted alone', () => {
    const p = planBatch([
      { index: 3, key: 'A' }, { index: 4, key: 'A' }, { index: 5, key: 'B' }, { index: 6, key: 'A' }, { index: 7, key: 'C' },
    ])
    expect(p.key).toBe('A')
    expect(p.batched).toEqual([3, 4, 6])
    expect(p.alone).toEqual([5, 7])
  })
  it('a tie takes the first key in reading order', () => {
    expect(planBatch([{ index: 1, key: 'B' }, { index: 2, key: 'A' }]).key).toBe('B')
  })
  it('a section whose document could not be read is counted alone', () => {
    expect(planBatch([{ index: 1, key: 'A' }, { index: 3, key: 'A' }, { index: 2, key: null }]).alone).toEqual([2])
  })
  it('no key shared by two sections: every section is counted alone (a one-section document would be laid out twice, C-003)', () => {
    const p = planBatch([{ index: 1, key: 'A' }, { index: 2, key: 'B' }, { index: 4, key: null }])
    expect(p.batched).toEqual([])
    expect(p.alone).toEqual([1, 2, 4])
    expect(planBatch([{ index: 9, key: 'A' }])).toEqual({ key: 'A', batched: [], alone: [9] })
  })
})

describe('checkSection (C-003: the batch section that is also counted alone)', () => {
  it('the largest section by markup size', () => {
    expect(checkSection([3, 4, 6], i => ({ 3: 9_000, 4: 33_000, 6: 12_000 })[i])).toBe(4)
  })
  it('a tie takes the first in batch order; unknown sizes count as 0', () => {
    expect(checkSection([5, 2, 9], i => (i === 9 ? undefined : 100))).toBe(5)
    expect(checkSection([7, 8], () => undefined)).toBe(7)
  })
  it('a one-section batch checks that section', () => {
    expect(checkSection([11], () => 1)).toBe(11)
  })
})

describe('selfCheck (C-003: a batch whose checked section counts differently alone is recounted alone)', () => {
  const counted: [number, number][] = [[3, 10], [4, 25], [6, 12]]
  it('agreement keeps the batch counts', () => {
    expect(selfCheck(counted, [4, 25], [0, 1])).toEqual({ mismatch: false, keep: counted, recount: [] })
  })
  it('a mismatch keeps only the alone count and recounts the other sections of the batch alone', () => {
    expect(selfCheck(counted, [4, 26], [])).toEqual({ mismatch: true, keep: [[4, 26]], recount: [3, 6] })
    expect(selfCheck(counted, [3, 9], [])).toEqual({ mismatch: true, keep: [[3, 9]], recount: [4, 6] })
  })
  it('a mismatch also recounts the sections earlier batches of this layout counted in a batch document (jlreq: found late)', () => {
    expect(selfCheck(counted, [4, 26], [20, 0, 1])).toEqual({ mismatch: true, keep: [[4, 26]], recount: [3, 6, 20, 0, 1] })
  })
  it('a one-section batch: its alone count is kept either way, nothing else of it to recount', () => {
    expect(selfCheck([[8, 5]], [8, 5], [])).toEqual({ mismatch: false, keep: [[8, 5]], recount: [] })
    expect(selfCheck([[8, 5]], [8, 4], [])).toEqual({ mismatch: true, keep: [[8, 4]], recount: [] })
  })
})

describe('boxPages (pages of one column box, as foliate View.expand counts them)', () => {
  const box = { left: 0, right: 370 }
  it('left-to-right columns grow to the right', () => {
    expect(boxPages({ left: 20, right: 3600 }, box, 370)).toBe(10)
  })
  it('right-to-left columns grow to the left (F-081)', () => {
    expect(boxPages({ left: 370 - 3600, right: 350 }, box, 370)).toBe(10)
  })
  it('never less than one page', () => {
    expect(boxPages({ left: 0, right: 0 }, box, 370)).toBe(1)
  })
})

describe('splitSource (a section cut into what the batch document needs, without building a DOM)', () => {
  const src = `<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" lang="en"><head><title>t</title>
<link rel="stylesheet" href="blob:a"/><link rel="icon" href="x"/><style>p{margin:0}</style></head>
<body class="x-ebookmaker"><p>One</p><p>Two</p></body></html>`
  it('keeps style sheets, html and body attributes and the body markup', () => {
    const x = splitSource(src)!
    expect(x.head).toEqual(['<link rel="stylesheet" href="blob:a"/>', '<style>p{margin:0}</style>'])
    expect(x.htmlAttrs).toBe('lang="en"')
    expect(x.bodyAttrs).toBe('class="x-ebookmaker"')
    expect(x.body).toBe('<p>One</p><p>Two</p>')
  })
  it('no body: null (counted alone)', () => {
    expect(splitSource('<html><p>x</p></html>')).toBeNull()
  })
})

describe('PageCounter batch mode', () => {
  it('a batch of one section (the 10 MB chapter) is counted alone once: no batch document, no second layout for the self-check', async () => {
    const { PageCounter } = await import('../src/reader/counter')
    const sections = [{ load: async () => 'blob:0', size: 10_000_000 }]
    const renderer = { pagedLayout: { width: 400, height: 800, gap: 28, columnWidth: 372, margin: 32 }, styles: '', busy: false }
    const msgs: any[] = []
    const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'en', 'ltr', m => msgs.push(m))
    const alone: number[] = []
    ;(counter as any).countAlone = async (i: number) => { alone.push(i); return 6277 }
    ;(counter as any).layoutBatch = async () => { throw new Error('no batch document') }
    const realFetch = globalThis.fetch
    let fetched = 0
    globalThis.fetch = (async () => { fetched++; throw new Error('no fetch') }) as any
    try { await counter.start(1) } finally { globalThis.fetch = realFetch }
    expect(fetched).toBe(0)
    expect(alone).toEqual([0])
    expect(msgs.filter(m => m.counts.length)).toEqual([{ gen: 1, counts: [[0, 6277]], sample: true, done: true }])
  })
})

describe('PageCounter alone mode (C-032: vertical books counted one section at a time in a foliate View)', () => {
  it('counts every section alone, sample first, never fetching batch sources, and reports ≈ then exact', async () => {
    const { PageCounter } = await import('../src/reader/counter')
    const sections = Array.from({ length: 15 }, (_, i) => ({ load: async () => `blob:${i}`, linear: i === 3 ? 'no' : undefined }))
    const layout = { width: 400, height: 800, gap: 28, columnWidth: 372, margin: 32, verticalPages: true }
    const renderer = { pagedLayout: layout, styles: ['', ''] as [string, string], busy: false }
    const msgs: any[] = []
    const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'ja', '', m => msgs.push(m), { alone: true })
    const counted: number[] = []
    ;(counter as any).countAlone = async (i: number) => { counted.push(i); return i + 1 }
    const realFetch = globalThis.fetch
    let fetched = 0
    globalThis.fetch = (async () => { fetched++; throw new Error('no fetch') }) as any
    try { await counter.start(1) } finally { globalThis.fetch = realFetch }
    expect(fetched).toBe(0)
    const linear = sections.map((_, i) => i).filter(i => i !== 3)
    expect([...counted].sort((a, b) => a - b)).toEqual(linear)
    expect(counted.slice(0, 12)).toEqual(stratifiedSample(linear, 12))
    const withCounts = msgs.filter(m => m.counts.length)
    expect(withCounts[0].sample).toBe(true)
    expect(withCounts.at(-1).done).toBe(true)
    expect(Object.fromEntries(withCounts.flatMap(m => m.counts))).toEqual(Object.fromEntries(linear.map(i => [i, i + 1])))
  })
  it('big sections: the sample split over several documents is still one sample message; done only on the last (C-062)', async () => {
    const { PageCounter } = await import('../src/reader/counter')
    const sections = Array.from({ length: 30 }, (_, i) => ({ load: async () => `blob:${i}`, size: 200_000 }))
    const renderer = { pagedLayout: { width: 400, height: 800, gap: 28, columnWidth: 372, margin: 32 }, styles: '', busy: false }
    const msgs: any[] = []
    const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'en', 'ltr', m => msgs.push(m), { alone: true })
    ;(counter as any).countAlone = async (i: number) => i + 1
    await counter.start(1)
    const withCounts = msgs.filter(m => m.counts.length)
    const sampleMsgs = withCounts.filter(m => m.sample)
    expect(sampleMsgs).toHaveLength(1)
    expect(sampleMsgs[0].counts.map((c: number[]) => c[0])).toEqual(stratifiedSample(sections.map((_, i) => i), 12))
    expect(withCounts[0]).toBe(sampleMsgs[0])
    expect(withCounts.filter(m => m.done)).toEqual([withCounts.at(-1)])
  })
  it('stopped while the sample is held: no sample message is sent', async () => {
    const { PageCounter } = await import('../src/reader/counter')
    const sections = Array.from({ length: 30 }, (_, i) => ({ load: async () => `blob:${i}`, size: 200_000 }))
    const renderer = { pagedLayout: { width: 400, height: 800, gap: 28, columnWidth: 372, margin: 32 }, styles: '', busy: false }
    const msgs: any[] = []
    const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'en', 'ltr', m => msgs.push(m), { alone: true })
    let n = 0
    ;(counter as any).countAlone = async (i: number) => { if (++n === 3) counter.stop(); return i + 1 }
    await counter.start(1)
    expect(msgs.filter(m => m.counts.length)).toEqual([])
  })
  it('waits while a page turn runs before each section', async () => {
    const { PageCounter } = await import('../src/reader/counter')
    const sections = [{ load: async () => 'a' }, { load: async () => 'b' }]
    const renderer = { pagedLayout: { width: 400, height: 800, gap: 28, columnWidth: 372, margin: 32 }, styles: '', busy: false }
    const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'ja', '', () => {}, { alone: true })
    const busyAt: boolean[] = []
    ;(counter as any).countAlone = async () => { busyAt.push(renderer.busy); renderer.busy = true; setTimeout(() => { renderer.busy = false }, 60); return 1 }
    await counter.start(1)
    expect(busyAt).toEqual([false, false])
  })
})

describe('PageCounter yields to the page (C-113 b: each step a background-priority task)', () => {
  const layout = { width: 400, height: 800, gap: 28, columnWidth: 372, margin: 32 }
  /** A stub task scheduler: counts the background tasks run so far; any other priority fails the test. */
  const withScheduler = async (run: (tasks: () => number) => Promise<void>) => {
    const g = globalThis as any
    let n = 0
    const priorities: string[] = []
    g.scheduler = { postTask: (cb: () => void, o: { priority: string }) => { priorities.push(o.priority); return new Promise(r => setTimeout(() => { n++; r(cb()) }, 1)) } }
    try { await run(() => n) } finally { delete g.scheduler }
    expect(new Set(priorities)).toEqual(new Set(['background']))
  }

  it('every section counted alone starts in its own background task', () =>
    withScheduler(async tasks => {
      const { PageCounter } = await import('../src/reader/counter')
      const sections = Array.from({ length: 15 }, (_, i) => ({ load: async () => `blob:${i}` }))
      const renderer = { pagedLayout: layout, styles: '', busy: false }
      const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'ja', '', () => {}, { alone: true })
      const at: number[] = []
      ;(counter as any).countAlone = async (i: number) => { at.push(tasks()); return i + 1 }
      await counter.start(1)
      expect(at).toHaveLength(15)
      at.forEach((n, k) => expect(n).toBeGreaterThan(k === 0 ? 0 : at[k - 1])) // a new task before each
    }))

  it('a shared batch: the batch document and its self-check count each start in a later background task', () =>
    withScheduler(async tasks => {
      const { PageCounter } = await import('../src/reader/counter')
      const sections = Array.from({ length: 3 }, (_, i) => ({ load: async () => `blob:${i}`, size: 100 * (i + 1) }))
      const renderer = { pagedLayout: layout, styles: '', busy: false }
      const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'en', 'ltr', () => {})
      const steps: [string, number][] = []
      ;(counter as any).layoutBatch = async (items: [number][]) => { steps.push(['batch', tasks()]); return items.map(([i]) => [i, 4]) }
      ;(counter as any).countAlone = async () => { steps.push(['check', tasks()]); return 4 }
      const realFetch = globalThis.fetch
      globalThis.fetch = (async () => ({ text: async () => '<html><body><p>x</p></body></html>' })) as any
      try { await counter.start(1) } finally { globalThis.fetch = realFetch }
      expect(steps.map(s => s[0])).toEqual(['batch', 'check'])
      expect(steps[0][1]).toBeGreaterThan(0)
      expect(steps[1][1]).toBeGreaterThan(steps[0][1])
    }))

  it('without the task scheduler: an idle callback with a short timeout (a busy page still gets its count soon)', async () => {
    const g = globalThis as any
    const timeouts: number[] = []
    g.requestIdleCallback = (cb: () => void, o: { timeout: number }) => { timeouts.push(o.timeout); return setTimeout(cb, 1) }
    try {
      const { PageCounter, IDLE_TIMEOUT_MS } = await import('../src/reader/counter')
      const sections = [{ load: async () => 'a' }, { load: async () => 'b' }]
      const renderer = { pagedLayout: layout, styles: '', busy: false }
      const msgs: any[] = []
      const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'ja', '', m => msgs.push(m), { alone: true })
      ;(counter as any).countAlone = async () => 2
      await counter.start(1)
      expect(msgs.at(-1).done).toBe(true)
      expect(timeouts.length).toBeGreaterThanOrEqual(2)
      expect(timeouts.every(t => t === IDLE_TIMEOUT_MS)).toBe(true)
      expect(IDLE_TIMEOUT_MS).toBeLessThanOrEqual(100)
    } finally { delete g.requestIdleCallback }
  })

  it('without either the count still runs (next task)', async () => {
    const { PageCounter } = await import('../src/reader/counter')
    expect((globalThis as any).requestIdleCallback).toBeUndefined()
    expect((globalThis as any).scheduler).toBeUndefined()
    const sections = [{ load: async () => 'a' }, { load: async () => 'b' }]
    const renderer = { pagedLayout: layout, styles: '', busy: false }
    const msgs: any[] = []
    const counter = new PageCounter(sections, () => renderer, () => ({}) as any, 'ja', '', m => msgs.push(m), { alone: true })
    ;(counter as any).countAlone = async () => 2
    await counter.start(1)
    expect(msgs.at(-1).done).toBe(true)
  })
})

describe('moveBodyEdges (C-132 (4): the batch document keeps the shown body top and bottom edges per section)', () => {
  const docWith = (css: string) => {
    const frame = document.createElement('iframe'); document.body.append(frame) // a document with a window, as the batch frame's
    const d = frame.contentDocument!
    const st = d.createElement('style'); st.textContent = css; d.head.append(st)
    d.body.innerHTML = '<div class="er-box"><p>a</p></div><div class="er-box"><p>b</p></div>'
    return d
  }
  const rules = (d: Document) => d.head.lastElementChild!.textContent!

  it('moves the body vertical padding and border into each box and takes them off the body', () => {
    const d = docWith('body { padding: 30px 10px 20px 70px; border-top: 2px solid rgb(255, 0, 0) }')
    moveBodyEdges(d)
    const css = rules(d)
    expect(css).toContain('.er-box::before{content:"";display:block!important;box-sizing:content-box!important;margin:0!important;padding:0!important;border:0!important;height:30px!important;border-top:2px solid rgb(255, 0, 0)!important;}')
    expect(css).toContain('.er-box::after{content:"";display:block!important;box-sizing:content-box!important;margin:0!important;padding:0!important;border:0!important;height:20px!important;}')
    const cs = d.defaultView!.getComputedStyle(d.body)
    expect([cs.paddingTop, cs.paddingBottom, cs.paddingLeft]).toEqual(['0px', '0px', '70px']) // sides: the batch CSS's job
    expect(css).toContain('body{padding-top:0!important;padding-bottom:0!important;border-top:0!important;border-bottom:0!important}')
  })

  it('adds nothing for a body without vertical padding or border', () => {
    const d = docWith('body { padding: 0 1em; margin: 8px }')
    const n = d.head.children.length
    moveBodyEdges(d)
    expect(d.head.children.length).toBe(n)
  })
})
