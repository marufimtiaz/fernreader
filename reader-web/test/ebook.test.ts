import { beforeAll, describe, expect, it, vi } from 'vitest'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { Blob as NodeBlob } from 'node:buffer'
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { MOBI } from '../vendor/foliate-js/mobi.js'
import { makeFB2 } from '../vendor/foliate-js/fb2.js'
import { CONVERTER_VERSION, addResolveCFI, fb2BinaryOf, kindleEmbedIndex, openEbook, trackMobiResources, unzlib } from '../src/reader/ebook'
import { textNodes } from '../src/reader/textpos'
import { flattenToc } from '../src/reader/toc'

/*
 * C-131: foliate-js's converters on the books tools/gen_ebooks.py writes. The section texts they produce are recorded in
 * bridge/fixtures/ebooks/text.json; core/ebook's EbookTextAgreementTest checks the Kotlin side against the same file, so
 * the search index and the page counts address the text the reader's documents have. UPDATE_EBOOK_GOLDEN=1 rewrites it.
 */

const ROOT = resolve(__dirname, '../..')
const GOLDEN = join(ROOT, 'bridge/fixtures/ebooks/text.json')
let dir = ''
const bytes = (name: string) => readFileSync(join(dir, name))
const file = (name: string) => new NodeBlob([bytes(name)]) as unknown as Blob

// jsdom has no object URLs (fb2.js makes one when imported); the converters only need distinct strings back
const objects = vi.hoisted(() => {
  let urls = 0
  const objects = new Map<string, unknown>()
  ;(URL as any).createObjectURL = (b: unknown) => { const u = `blob:test/${++urls}`; objects.set(u, b); return u }
  ;(URL as any).revokeObjectURL = (u: string) => { objects.delete(u) }
  ;(globalThis as any).CSS ??= { escape: (s: string) => s.replace(/["\\]/g, '\\$&') }
  // jsdom has no innerText (mobi.js reads MOBI 6 contents labels with it); the WebView does
  if (!('innerText' in HTMLElement.prototype)) Object.defineProperty(HTMLElement.prototype, 'innerText', { get() { return this.textContent } })
  return objects
})

beforeAll(() => {
  dir = mkdtempSync(join(tmpdir(), 'fr-ebooks-'))
  execFileSync('python3', ['-I', join(ROOT, 'tools/gen_ebooks.py'), dir])
})

const sha = (s: string) => createHash('sha256').update(s, 'utf8').digest('hex')
const text = (doc: Document) => textNodes(doc).map(n => n.data).join('')

async function sectionTexts(book: any): Promise<({ length: number; sha256: string } | null)[]> {
  const out = []
  for (const s of book.sections) {
    const doc = s.createDocument ? await s.createDocument() : null
    out.push(doc ? { length: text(doc).length, sha256: sha(text(doc)) } : null)
  }
  return out
}

const openMobi = (name: string) => new MOBI({ unzlib }).open(file(name))
const openFb2 = (name: string) => makeFB2(file(name))

describe('converters on generated books', () => {
  it('MOBI 6: sections at page breaks, metadata, contents from the guide, cover', async () => {
    const book: any = await openMobi('generated-mobi6.mobi')
    expect(book.sections.length).toBe(192) // title page, contents, 190 chapters
    expect(book.metadata.title).toBe('The Generated Voyage')
    expect(book.metadata.author).toEqual(['Edmund Hale'])
    expect(book.toc.length).toBe(190)
    expect(book.toc[16].label).toBe('Chapter 17')
    const [index] = book.splitTOCHref(book.toc[16].href)
    expect(text(await book.sections[index].createDocument())).toContain('MARKERWORDMOBI')
    expect((await book.getCover()).size).toBeGreaterThan(100)
  })

  it('KF8: skeleton sections, metadata, contents resolve synchronously for the panel', async () => {
    const book: any = await openMobi('generated-kf8.azw3')
    expect(book.sections.length).toBe(12)
    expect(book.metadata.title).toBe('The Generated Atlas')
    expect(text(await book.sections[2].createDocument())).toContain('MARKERWORDKF')
    // contents from the NCX index: the panel resolves each entry to its section at once
    expect(book.toc.length).toBe(12)
    const toc = flattenToc(book, () => true)
    expect(toc[2]).toMatchObject({ label: 'Chapter 3', missing: false })
    expect(book.splitTOCHref(book.toc[2].href)[0]).toBe(2)
    expect((await book.getCover()).size).toBeGreaterThan(100)
  })

  it('FB2: one section per top-level element, notes last and not linear, metadata, cover', async () => {
    const book: any = await openFb2('generated-fb2.fb2')
    expect(book.metadata.title).toBe('The Generated Chronicle')
    expect(book.metadata.identifier).toBe('fernreader-test-131')
    expect(book.sections.at(-1).linear).toBe('no')
    expect(book.sections.length).toBe(1 + 1 + 100 + 1) // title, epigraph, chapters, notes
    const toc = flattenToc(book, () => true)
    expect(toc.find(t => t.label === 'Chapter 17')?.missing).toBe(false)
    const hit = await Promise.all(book.sections.map(async (s: any) => text(await s.createDocument()).includes('MARKERWORDFB ')))
    expect(hit.indexOf(true)).toBe(18) // title, epigraph, chapter 1 ... chapter 17
    expect(await book.getCover()).toBeTruthy()
  })

  it('FB2 in windows-1251 is decoded by its declaration', async () => {
    const book: any = await openFb2('generated-cp1251.fb2')
    expect(book.metadata.title).toBe('Тихая гавань')
  })
})

describe('section texts agree with core/ebook (golden file)', () => {
  const books = ['generated-mobi6.mobi', 'generated-mobi6-small.mobi', 'generated-kf8.azw3', 'generated-fb2.fb2', 'generated-cp1251.fb2']
  it('matches bridge/fixtures/ebooks/text.json', async () => {
    const now: Record<string, unknown> = { converterVersion: CONVERTER_VERSION }
    for (const b of books) now[b] = await sectionTexts(b.endsWith('.fb2') ? await openFb2(b) : await openMobi(b))
    if (process.env.UPDATE_EBOOK_GOLDEN || !existsSync(GOLDEN)) writeFileSync(GOLDEN, JSON.stringify(now, null, 1) + '\n')
    expect(now).toEqual(JSON.parse(readFileSync(GOLDEN, 'utf8')))
  })
})

describe('determinism (C-131 (2): locators stay on the same text)', () => {
  const serialize = (d: Document) => new XMLSerializer().serializeToString(d)

  it('the same file converts to the same documents', async () => {
    for (const name of ['generated-mobi6.mobi', 'generated-kf8.azw3', 'generated-fb2.fb2']) {
      const a: any = name.endsWith('.fb2') ? await openFb2(name) : await openMobi(name)
      const b: any = name.endsWith('.fb2') ? await openFb2(name) : await openMobi(name)
      for (const i of [0, 1, a.sections.length - 1]) {
        const da = await a.sections[i].createDocument?.(), db = await b.sections[i].createDocument?.()
        expect(da && serialize(da)).toBe(db && serialize(db))
      }
    }
  })

  it('KF8: a section parses the same whatever was loaded before it (PATCHES.md)', async () => {
    const a: any = await openMobi('generated-kf8.azw3')
    const first = serialize(await a.sections[5].createDocument())
    const b: any = await openMobi('generated-kf8.azw3')
    for (let i = 11; i >= 0; i--) await b.sections[i].load()
    expect(serialize(await b.sections[5].createDocument())).toBe(first)
  })

  it('the vendored converters are the recorded ones (an update is a locator migration: bump CONVERTER_VERSION)', () => {
    const h = (f: string) => createHash('sha256').update(readFileSync(resolve(__dirname, '../vendor/foliate-js', f))).digest('hex')
    expect(CONVERTER_VERSION).toBe(1)
    expect(h('fb2.js')).toBe(FB2_SHA256) // upstream + the contents-label patch (documents unchanged: C-132 test below)
    expect(h('mobi.js')).toBe(MOBI_SHA256) // upstream + the per-section document type patch
  })
})

const FB2_SHA256 = 'b816e25e4bc32e12c2c3a09da72dddaece1b4b9fd0d41ca17bdc6d3e9375807e'
const MOBI_SHA256 = '8607e63a53aef83c5abb0d483a8275675c5a6eada481c206d35e8270f074da81'

describe('resources for the image viewer (C-120)', () => {
  it('kindle:embed ids are base 32 and one-based', () => {
    expect(kindleEmbedIndex('kindle:embed:0002?mime=image/png')).toBe(1)
    expect(kindleEmbedIndex('kindle:embed:000A')).toBe(9)
    expect(kindleEmbedIndex('kindle:flow:0001?mime=text/css')).toBeNull()
  })

  it('MOBI 6 and KF8 pictures map back to their resource record', async () => {
    for (const [name, index, res] of [['generated-mobi6.mobi', 4, 'res/1'], ['generated-kf8.azw3', 1, 'res/1']] as const) {
      const book: any = await openMobi(name)
      const hrefOf = trackMobiResources(book)
      await book.sections[index].load()
      const known = [...objects.keys()].map(hrefOf).filter(Boolean)
      expect(known).toContain(res)
    }
  })

  it('an FB2 picture maps back to its binary', async () => {
    const source = bytes('generated-fb2.fb2').toString('utf8')
    const book: any = await openFb2('generated-fb2.fb2')
    const doc: Document = await book.sections[6].createDocument() // chapter 5 has the plate
    const src = doc.querySelector('img')!.getAttribute('src')!
    expect(fb2BinaryOf(source, src)).toBe('bin/plate.png')
    expect(fb2BinaryOf(source, 'data:image/png;base64,AAAA')).toBeNull()
    expect(fb2BinaryOf(source, 'blob:x')).toBeNull()
  })

  it('openEbook fetches <base>/book and converts it', async () => {
    const fetchFn = (async (url: string) => {
      expect(url).toBe('/book/s1/book')
      return new Response(bytes('generated-fbz-inner.fb2'))
    }) as unknown as typeof fetch
    writeFileSync(join(dir, 'generated-fbz-inner.fb2'), bytes('generated-cp1251.fb2'))
    const { book, hrefOf } = await openEbook('/book/s1', 'fb2', fetchFn)
    expect(book.metadata.language).toBe('ru')
    expect(hrefOf('blob:none')).toBeUndefined()
  })
})

describe('saved positions and highlights resolve (foliate fake CFIs)', () => {
  it('resolveCFI gives the section and the range in its document', async () => {
    const CFI: any = await import('../vendor/foliate-js/epubcfi.js')
    for (const [name, index] of [['generated-mobi6.mobi', 18], ['generated-kf8.azw3', 2], ['generated-fb2.fb2', 18]] as const) {
      const book: any = name.endsWith('.fb2') ? await openFb2(name) : await openMobi(name)
      expect(book.resolveCFI).toBeUndefined()
      addResolveCFI(book)
      const doc: Document = await book.sections[index].createDocument()
      const p = doc.body.querySelectorAll('p')[1]!
      const t0 = p.firstChild as Text
      const r = doc.createRange(); r.setStart(t0, 4); r.setEnd(t0, 20)
      const cfi = CFI.joinIndir(CFI.fake.fromIndex(index), CFI.fromRange(r)) // as view.getCFI writes it
      const t = book.resolveCFI(cfi)
      expect(t.index).toBe(index)
      expect(t.anchor(doc).toString()).toBe(t0.data.slice(4, 20))
    }
  })

  it('openEbook gives the book its resolveCFI', async () => {
    const fetchFn = (async () => new Response(bytes('generated-mobi6-small.mobi'))) as unknown as typeof fetch
    const { book } = await openEbook('/book/s2', 'mobi', fetchFn)
    expect(book.resolveCFI('epubcfi(/6/4!/4)').index).toBe(1)
  })
})

describe('FB2 contents labels (C-132 (1): local patch to fb2.js)', () => {
  // titles of several <p> with no whitespace between them, an empty-line, inline markup, and the usual indented form
  const MULTILINE = '<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" ' +
    'xmlns:l="http://www.w3.org/1999/xlink"><description><title-info><book-title>Lines</book-title><lang>en</lang></title-info>' +
    '<document-info><id>c132-lines</id></document-info></description><body><title><p>Book</p><p>Title</p></title>' +
    '<section id="a"><title><p>Part One</p><p><emphasis>The</emphasis> Begin<strong>ning</strong></p></title><p>First.</p>' +
    '<section id="b"><title><p>Chapter</p><empty-line/><p>One</p></title><p>Second.</p></section></section>' +
    '<section id="c"><title>\n  <p>Spaced</p>\n  <p>Lines</p>\n</title><p>Third.</p></section></body></FictionBook>'
  const openString = (s: string) => makeFB2(new NodeBlob([s]) as unknown as Blob)
  const serialize = (d: Document) => new XMLSerializer().serializeToString(d)
  const labels = (items: any[]): unknown[] => items.map(t => t.subitems ? [t.label, labels(t.subitems)] : t.label)

  it('a multi-line title joins its lines with a space', async () => {
    const book: any = await openString(MULTILINE)
    expect(labels(book.toc)).toEqual(['Book Title', ['Part One The Beginning', ['Chapter One']], 'Spaced Lines'])
    const gen: any = await openFb2('generated-fb2.fb2')
    expect(gen.toc[0].label).toBe('The Generated Chronicle Ada Fernley') // <title><p>title</p><p>author</p></title>
    expect(gen.toc[2].label).toBe('Chapter 1')
  })

  it('section documents are byte-identical to upstream fb2.js (locators unchanged)', async () => {
    const now: Record<string, string[]> = {}
    for (const [name, book] of [['multiline', await openString(MULTILINE)], ['generated-fb2.fb2', await openFb2('generated-fb2.fb2')],
      ['generated-cp1251.fb2', await openFb2('generated-cp1251.fb2')]] as [string, any][]) {
      now[name] = await Promise.all(book.sections.map(async (s: any) => sha(serialize(await s.createDocument())) + ':' + s.size))
    }
    expect(Object.fromEntries(Object.entries(now).map(([k, v]) => [k, sha(v.join('\n'))]))).toEqual(FB2_UPSTREAM_DOCUMENTS)
  })
})

/** SHA-256 over each section's serialized createDocument() and size, made with upstream fb2.js before the C-132 patch. */
const FB2_UPSTREAM_DOCUMENTS = {
  'multiline': '264ceee89e2f0c1379df76005392bdab31b651b8be2aadcbc0ff6f501ddfa9b4',
  'generated-fb2.fb2': '61b10ba6b5d322261aca482abf698c020fed0db0efdfa0b4febabd173dc7d420',
  'generated-cp1251.fb2': 'd6ac1479fa4571f9aa9bb3b1b36a9e19d682d268e325ace4707ad8def696fdd9',
}
