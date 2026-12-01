/**
 * C-131: MOBI (MOBI 6, KF8: .mobi, .azw, .azw3) and FB2 (.fb2, .fbz, .fb2.zip) books, converted by foliate-js's own
 * converters (vendor/foliate-js/mobi.js, fb2.js) from the file the app serves at `<base>/book`. For an FB2 archive the
 * app serves the archive's `.fb2` entry, so the reader never unzips.
 *
 * The converted documents are what highlights (CFIs) and search hits (text offsets) point into, so they must not change
 * for the same file: the converters are deterministic (mobi.js carries one patch for that, PATCHES.md), and any change
 * to them is a locator migration: bump [CONVERTER_VERSION] with core/ebook's CONVERTER_VERSION.
 */
import { MOBI } from '../../vendor/foliate-js/mobi.js'
import { makeFB2 } from '../../vendor/foliate-js/fb2.js'
import * as CFI from '../../vendor/foliate-js/epubcfi.js'

/** Version of the converted documents; must equal `app.fernreader.core.ebook.CONVERTER_VERSION`. */
export const CONVERTER_VERSION = 1

export type EbookFormat = 'mobi' | 'fb2'

/** zlib inflate for KF8's compressed fonts (mobi.js awaits it), with the platform's DecompressionStream. */
export async function unzlib(data: Uint8Array): Promise<Uint8Array> {
  const stream = new Blob([data as Uint8Array<ArrayBuffer>]).stream().pipeThrough(new DecompressionStream('deflate'))
  return new Uint8Array(await new Response(stream).arrayBuffer())
}

/** `kindle:embed:XXXX` (base 32) to the resource index mobi.js loads for it (`id - 1`); null for anything else. */
export function kindleEmbedIndex(uri: string): number | null {
  const m = /^kindle:embed:(\w+)/.exec(uri)
  if (!m) return null
  const id = parseInt(m[1]!, 32)
  return Number.isFinite(id) && id >= 1 ? id - 1 : null
}

/**
 * Remembers which resource each blob: URL the MOBI converter makes stands for (`res/<index>`, the app serves the record),
 * so a long-pressed picture can be shown in the image viewer (C-120). Wraps the book's own `loadResource`; the
 * converter calls it through `this`, so every image goes through the wrapper.
 */
export function trackMobiResources(book: any): (url: string) => string | undefined {
  const hrefs = new Map<string, string>()
  const load = book.loadResource?.bind(book)
  if (typeof load !== 'function') return () => undefined
  book.loadResource = async (arg: number | string) => {
    const url = await load(arg)
    const index = typeof arg === 'number' ? arg : kindleEmbedIndex(String(arg))
    if (typeof url === 'string' && url.startsWith('blob:') && index != null) hrefs.set(url, `res/${index}`)
    return url
  }
  return (url: string) => hrefs.get(url)
}

const BINARY = /<(?:[\w.-]+:)?binary\b([^>]*)>/g
const ID = /\bid\s*=\s*(?:"([^"]*)"|'([^']*)')/

/**
 * An FB2 picture is a data: URL the converter built from a `<binary>` (`data:<type>;base64,<text>`): the binary whose text
 * it is, as `bin/<id>` (the app serves the decoded bytes). Only runs on a long-press; null when none matches.
 */
export function fb2BinaryOf(source: string, src: string): string | null {
  const comma = src.indexOf(',')
  if (!src.startsWith('data:') || comma < 0) return null
  const data = src.slice(comma + 1)
  for (const m of source.matchAll(BINARY)) {
    const start = m.index! + m[0].length
    if (source.startsWith(data, start) && source.startsWith('</', start + data.length)) {
      const id = ID.exec(m[1]!)
      const v = id?.[1] ?? id?.[2]
      return v ? `bin/${v}` : null
    }
  }
  return null
}

/**
 * The converters' books have no `resolveCFI` (foliate's EPUB has one): their CFIs are foliate's "fake" ones, the first
 * step naming the section (`/6/<(index + 1) * 2>`), as `view.getCFI` writes them. This is view.js's own fallback
 * (`View.resolveCFI`), put on the book so the app's code (saved positions, highlights, bookmarks) resolves them too.
 */
export function addResolveCFI(book: any): void {
  if (typeof book.resolveCFI === 'function') return
  book.resolveCFI = (cfi: string) => {
    const parts = (CFI as any).parse(cfi)
    const index = (CFI as any).fake.toIndex((parts.parent ?? parts).shift())
    const anchor = (doc: Document) => (CFI as any).toRange(doc, parts)
    return { index, anchor }
  }
}

export type OpenedEbook = { book: any; hrefOf: (url: string) => string | undefined }

/** Fetches the book file and converts it; throws when the converter cannot read it. */
export async function openEbook(base: string, format: EbookFormat, fetchFn: typeof fetch = fetch): Promise<OpenedEbook> {
  const res = await fetchFn(`${base}/book`)
  if (!res.ok) throw new Error(`book: HTTP ${res.status}`)
  const blob = await res.blob()
  if (format === 'mobi') {
    const book = await new MOBI({ unzlib }).open(blob)
    addResolveCFI(book)
    const hrefOf = trackMobiResources(book)
    return { book, hrefOf }
  }
  const [book, source] = await Promise.all([makeFB2(blob), blob.text()])
  addResolveCFI(book)
  return { book, hrefOf: (url: string) => fb2BinaryOf(source, url) ?? undefined }
}
