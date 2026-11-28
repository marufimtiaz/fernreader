import { describe, expect, it } from 'vitest'
import { imagePath, MIN_IMAGE_PX, resolveEntry, pressedImage } from '../src/reader/images'

const SVG = 'http://www.w3.org/2000/svg'
const XLINK = 'http://www.w3.org/1999/xlink'

/** jsdom lays nothing out: each element's box is given. */
function sized<T extends Element>(el: T, width: number, height: number): T {
  el.getBoundingClientRect = () => ({ width, height, left: 0, top: 0, right: width, bottom: height, x: 0, y: 0, toJSON: () => ({}) }) as DOMRect
  return el
}
const body = (html: string) => { document.body.innerHTML = html; return document.body }

describe('C-120 pressedImage', () => {
  it('an img shown at least 80 px both ways is a picture to open, with its alt text and displayed size', () => {
    const img = sized(body('<p><img src="blob:x/1" alt=" A map "></p>').querySelector('img')!, 300.4, 80)
    expect(pressedImage(img)).toMatchObject({ el: img, src: 'blob:x/1', alt: 'A map', width: 300, height: 80 })
  })
  it.each([[79, 300], [300, 79.5], [20, 20]])('an img shown %s x %s px is inline: not opened', (w, h) => {
    const img = sized(body('<img src="blob:x/1">').querySelector('img')!, w, h)
    expect(pressedImage(img)).toBeNull()
  })
  it('the threshold is 80', () => expect(MIN_IMAGE_PX).toBe(80))
  it('an image inside a link stays a link', () => {
    const img = sized(body('<a href="c2.xhtml"><span><img src="blob:x/1"></span></a>').querySelector('img')!, 400, 400)
    expect(pressedImage(img)).toBeNull()
  })
  it('text, or an img without a source, is no picture', () => {
    expect(pressedImage(body('<p>words</p>').querySelector('p'))).toBeNull()
    expect(pressedImage(sized(body('<img>').querySelector('img')!, 400, 400))).toBeNull()
    expect(pressedImage(null)).toBeNull()
  })
  it('an SVG image (xlink:href or href) is a picture; its title is the alt text', () => {
    const b = body('')
    const svg = b.appendChild(document.createElementNS(SVG, 'svg'))
    const title = svg.appendChild(document.createElementNS(SVG, 'title')); title.textContent = 'Cover'
    const image = sized(svg.appendChild(document.createElementNS(SVG, 'image')), 600, 900)
    image.setAttributeNS(XLINK, 'xlink:href', 'blob:x/cover')
    expect(pressedImage(image)).toMatchObject({ el: image, src: 'blob:x/cover', alt: 'Cover', width: 600, height: 900 })
    image.removeAttributeNS(XLINK, 'href'); image.setAttribute('href', 'blob:x/c2')
    expect(pressedImage(image)?.src).toBe('blob:x/c2')
  })
  it('a tap on an SVG wrapper outside its one image opens that image; a drawing of several parts does not', () => {
    const b = body('')
    const svg = sized(b.appendChild(document.createElementNS(SVG, 'svg')), 1000, 1000)
    const image = sized(svg.appendChild(document.createElementNS(SVG, 'image')), 600, 900)
    image.setAttributeNS(XLINK, 'xlink:href', 'blob:x/cover')
    expect(pressedImage(svg)?.el).toBe(image)
    svg.appendChild(document.createElementNS(SVG, 'image'))
    expect(pressedImage(svg)).toBeNull()
    const drawing = sized(b.appendChild(document.createElementNS(SVG, 'svg')), 500, 500)
    expect(pressedImage(drawing.appendChild(document.createElementNS(SVG, 'circle')))).toBeNull()
  })
})

describe('C-120 imagePath', () => {
  const hrefs = new Map([['blob:x/1', 'OEBPS/images/a.jpg'], ['blob:x/svg', 'OEBPS/images/d.svg']])
  const hrefOf = (u: string) => hrefs.get(u)
  it('a blob: URL is the entry foliate loaded it from', () => expect(imagePath('blob:x/1', 'OEBPS/text/c1.xhtml', hrefOf)).toBe('OEBPS/images/a.jpg'))
  it('an unknown blob: URL gives none', () => expect(imagePath('blob:x/9', 'OEBPS/c1.xhtml', hrefOf)).toBeNull())
  it('a reference foliate left alone resolves against the section', () => {
    expect(imagePath('../images/b%20c.png#x', 'OEBPS/text/c1.xhtml', hrefOf)).toBe('OEBPS/images/b c.png')
    expect(imagePath('/img/top.gif', 'OEBPS/text/c1.xhtml', hrefOf)).toBe('img/top.gif')
  })
  it('external, data: and vector images give none', () => {
    for (const s of ['https://example.com/a.jpg', 'data:image/png;base64,AAAA', '//cdn/a.png', 'blob:x/svg', 'pics/v.SVG'])
      expect(imagePath(s, 'OEBPS/c1.xhtml', hrefOf)).toBeNull()
  })
  it('resolveEntry stays inside the book', () => {
    expect(resolveEntry('../../../a.jpg', 'OEBPS/c1.xhtml')).toBe('a.jpg')
    expect(resolveEntry('i.jpg', 'c 1.xhtml')).toBe('i.jpg')
  })
})
