/**
 * C-120: a tap on a large picture opens it in the app's image viewer. Which element a tap picked, whether it counts as
 * large, and which book entry it shows.
 */

/** Shown at least this many CSS px (= dp in the reader's WebView) in both directions; smaller ones are inline or decorative. */
export const MIN_IMAGE_PX = 80

const XLINK = 'http://www.w3.org/1999/xlink'

export type TappedImage = { el: Element; src: string; alt: string; width: number; height: number }

/** The picture an element belongs to: an `<img>`, an SVG `<image>`, or the one `<image>` of an `<svg>` wrapper. */
function pictureOf(target: Element): Element | null {
  const el = target.closest('img, image, svg')
  if (!el) return null
  if (el.localName !== 'svg') return el
  const images = el.querySelectorAll('image')
  return images.length === 1 ? images[0]! : null
}

function srcOf(el: Element): string | null {
  if (el.localName === 'img') return el.getAttribute('src')
  return el.getAttributeNS(XLINK, 'href') ?? el.getAttribute('href') ?? el.getAttribute('xlink:href')
}

/** The picture's text alternative: `alt`, else an aria-label, else the SVG `<title>` of the image or its wrapper. */
function altOf(el: Element): string {
  const own = el.getAttribute('alt') ?? el.getAttribute('aria-label')
  if (own != null) return own.trim()
  const svg = el.closest('svg')
  const title = [el, svg].map(e => e && [...e.children].find(c => c.localName === 'title')).find(Boolean)
  return title?.textContent?.trim() ?? svg?.getAttribute('aria-label')?.trim() ?? ''
}

/**
 * The picture a tap on [target] opens, or null: nothing pictured, a picture inside a link (the link is followed), or one
 * shown smaller than [MIN_IMAGE_PX] in either direction.
 */
export function tappedImage(target: Element | null): TappedImage | null {
  if (!target || target.closest('a[href]')) return null
  const el = pictureOf(target)
  if (!el || el.closest('a[href]')) return null
  const src = srcOf(el)
  if (!src) return null
  const r = el.getBoundingClientRect()
  if (!(r.width >= MIN_IMAGE_PX && r.height >= MIN_IMAGE_PX)) return null
  return { el, src, alt: altOf(el), width: Math.round(r.width), height: Math.round(r.height) }
}

/**
 * The book entry an image's [src] names. foliate shows a section's resources from blob: URLs ([hrefOf] maps one back
 * to its entry); a reference it left alone resolves against the section's entry [sectionHref]. External, data: and
 * vector (SVG) images give null: the viewer decodes raster images only.
 */
export function imagePath(src: string, sectionHref: string | undefined, hrefOf: (url: string) => string | undefined): string | null {
  let path: string | null
  if (src.startsWith('blob:')) path = hrefOf(src) ?? null
  else if (/^[a-z][\w+.-]*:/i.test(src) || src.startsWith('//')) path = null
  else path = resolveEntry(src, sectionHref ?? '')
  return path && !/\.svgz?$/i.test(path) ? path : null
}

/** [rel] (a relative URL in the book) against the entry [base]: the entry path, its fragment and query dropped. */
export function resolveEntry(rel: string, base: string): string | null {
  try {
    const u = new URL(rel, 'https://book.invalid/' + base.split('/').map(encodeURIComponent).join('/'))
    if (u.host !== 'book.invalid') return null
    return decodeURIComponent(u.pathname.slice(1)) || null
  } catch { return null }
}
