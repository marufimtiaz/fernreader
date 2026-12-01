import { describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { Bridge } from '../src/bridge/bridge'
import type { ToWeb } from '../src/bridge/protocol'

const fixture = (n: string) => readFileSync(resolve(__dirname, `../../bridge/fixtures/${n}.json`), 'utf8').trim()

describe('protocol v1', () => {
  it.each(['open', 'openChapterTexts', 'openContinued', 'openHistory', 'close', 'next', 'prev', 'goTo', 'goToSeek', 'setSettings', 'goToFraction', 'goToFractionSeek', 'goToText', 'clearSearchHighlight', 'back', 'closeFootnote', 'setBookmarks', 'addAnnotation', 'clearSelection', 'setAnnotations', 'removeAnnotation', 'goToOffset', 'textOffsets', 'rangeText', 'countPages', 'selectionDrag'])('dispatches %s to handlers unchanged', name => {
    const seen: ToWeb[] = []
    const b = new Bridge(vi.fn())
    b.onMessage(m => seen.push(m))
    b.receive(fixture(name))
    expect(seen).toEqual([JSON.parse(fixture(name))])
  })
  it.each([{}, { fontScale: 'x' }, { ...JSON.parse(fixture('setSettings')).settings, theme: 'neon' }, { ...JSON.parse(fixture('setSettings')).settings, chapters: 'sideways' }, { ...JSON.parse(fixture('setSettings')).settings, topInset: 'x' }, { ...JSON.parse(fixture('setSettings')).settings, topInset: -1 }])('drops setSettings with bad settings %#', settings => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(JSON.stringify({ v: 1, type: 'setSettings', settings })); expect(h).not.toHaveBeenCalled()
  })
  it('C-085: chapters is optional (an older app sends none) and the chapter texts are optional strings', () => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    const { chapters: _, ...older } = JSON.parse(fixture('setSettings')).settings
    b.receive(JSON.stringify({ v: 1, type: 'setSettings', settings: older })); expect(h).toHaveBeenCalledTimes(1)
    b.receive(JSON.stringify({ ...JSON.parse(fixture('openChapterTexts')), texts: { missingPart: 'm', nextChapter: 3 } })); expect(h).toHaveBeenCalledTimes(1)
  })
  it.each([[0], [1.5], ['2'], {}])('C-085: drops an open whose continued sections are malformed %#', continued => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(JSON.stringify({ ...JSON.parse(fixture('openContinued')), continued })); expect(h).not.toHaveBeenCalled()
  })
  it.each([['a', 1], 'a', {}])('C-132 (7): drops an open whose history is malformed %#', history => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(JSON.stringify({ ...JSON.parse(fixture('openHistory')), history })); expect(h).not.toHaveBeenCalled()
  })
  it.each(['{"v":1,"type":"countPages","sessionId":"s","gen":1}', '{"v":1,"type":"countPages","sessionId":"s","gen":1.5,"run":true}', '{"v":1,"type":"countPages","gen":1,"run":true}'])('C-108: drops malformed countPages %#', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(json); expect(h).not.toHaveBeenCalled()
  })
  it('still ignores unknown types', () => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(fixture('unknown')); expect(h).not.toHaveBeenCalled()
  })
  it.each(['null', '42', '"x"', '[]', 'true'])('ignores non-object JSON %s without throwing', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    expect(() => b.receive(json)).not.toThrow(); expect(h).not.toHaveBeenCalled()
  })
  it.each(['{"v":1,"type":"setBookmarks","sessionId":"x"}', '{"v":1,"type":"setBookmarks","sessionId":"x","cfis":[1]}', '{"v":1,"type":"setBookmarks","cfis":[]}'])('drops malformed setBookmarks %#', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(json); expect(h).not.toHaveBeenCalled()
  })
  it.each(['opened', 'relocate', 'painted', 'seeked', 'tap', 'error', 'pageCounts', 'history', 'footnote', 'externalLink', 'pageBookmarks', 'selection', 'annotationTapped', 'countReady', 'imageLongPressed', 'selectionHandle'])('%s fixture is well-formed JSON with v and type', name => {
    const m = JSON.parse(fixture(name)); expect(m.v).toBe(1); expect(m.type).toBe(name)
  })
  it('C-132 (7): the history fixture with its entries is well-formed', () => {
    const m = JSON.parse(fixture('historyEntries')); expect(m.type).toBe('history'); expect(m.entries).toHaveLength(m.depth)
  })
  it('the textOffsets answer fixture is well-formed', () => {
    const m = JSON.parse(fixture('textOffsetsAnswer')); expect(m.type).toBe('textOffsets'); expect(m.offsets).toEqual([[1, 10], [-1, -1]])
  })
  it('C-127: the rangeText answer fixture is well-formed', () => {
    const m = JSON.parse(fixture('rangeTextAnswer')); expect(m.type).toBe('rangeText'); expect(m.id).toBe(3); expect(m.text).toBe('quick brown fox')
  })
  it.each(['{"v":1,"type":"rangeText","sessionId":"s","id":1}', '{"v":1,"type":"rangeText","sessionId":"s","id":"1","cfi":"c"}', '{"v":1,"type":"rangeText","id":1,"cfi":"c"}'])('C-127: drops malformed rangeText %#', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(json); expect(h).not.toHaveBeenCalled()
  })
  it('the cleared selection fixture is a selection without a CFI', () => {
    const m = JSON.parse(fixture('selectionCleared')); expect(m.type).toBe('selection'); expect(m.cfi).toBeNull(); expect(m.text).toBe('')
  })
  it.each([
    '{"v":1,"type":"addAnnotation","sessionId":"s","id":"a","cfi":"c","color":"yellow"}',
    '{"v":1,"type":"addAnnotation","sessionId":"s","id":"a","cfi":"c","color":"yellow","style":"strike"}',
    '{"v":1,"type":"addAnnotation","sessionId":"s","id":1,"cfi":"c","color":"yellow","style":"highlight"}',
    '{"v":1,"type":"addAnnotation","id":"a","cfi":"c","color":"yellow","style":"highlight"}',
    '{"v":1,"type":"addAnnotation","sessionId":"s","id":"a","color":"yellow","style":"underline"}',
  ])('drops malformed addAnnotation %s', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(json); expect(h).not.toHaveBeenCalled()
  })
  it.each([
    '{"v":1,"type":"setAnnotations","sessionId":"s"}',
    '{"v":1,"type":"setAnnotations","items":[]}',
    '{"v":1,"type":"setAnnotations","sessionId":"s","items":[{"id":"a","cfi":"c","color":"yellow"}]}',
    '{"v":1,"type":"setAnnotations","sessionId":"s","items":[null]}',
    '{"v":1,"type":"removeAnnotation","sessionId":"s"}',
    '{"v":1,"type":"removeAnnotation","id":"a"}',
  ])('drops malformed annotation list messages %s', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    b.receive(json); expect(h).not.toHaveBeenCalled()
  })
  it.each([
    '{"v":1,"type":"open","sessionId":"x"}',
    '{"v":1,"type":"open","sessionId":1,"texts":{"missingPart":"a"}}',
    '{"v":1,"type":"open","sessionId":"x","texts":{"missingPart":2}}',
    '{"v":1,"type":"open","sessionId":"x","position":5,"texts":{"missingPart":"a"}}',
    '{"v":1,"type":"goTo"}',
    '{"v":1,"type":"goTo","target":"c1.xhtml","id":"1"}',
    '{"v":1,"type":"goToText","sectionIndex":1,"offset":2,"length":3}',
    '{"v":1,"type":"goToText","sectionIndex":"1","offset":2,"length":3,"needle":"x"}',
    '{"v":1,"type":"goToText","sectionIndex":-1,"offset":2,"length":3,"needle":"x"}',
    '{"v":1,"type":"goToText","sectionIndex":1,"offset":2.5,"length":3,"needle":"x"}',
    '{"v":1,"type":"goToOffset","sectionIndex":1}',
    '{"v":1,"type":"goToOffset","sectionIndex":-1,"offset":2}',
    '{"v":1,"type":"goToOffset","sectionIndex":1,"offset":"2"}',
    '{"v":1,"type":"textOffsets","sessionId":"s","id":1}',
    '{"v":1,"type":"textOffsets","sessionId":"s","id":"1","cfis":[]}',
    '{"v":1,"type":"textOffsets","id":1,"cfis":["c"]}',
  ])('ignores malformed message %s without throwing', json => {
    const h = vi.fn(); const b = new Bridge(vi.fn()); b.onMessage(h)
    expect(() => b.receive(json)).not.toThrow(); expect(h).not.toHaveBeenCalled()
  })
  it('a throwing handler does not stop later handlers', () => {
    const h = vi.fn(); const b = new Bridge(vi.fn())
    b.onMessage(() => { throw new Error('boom') }); b.onMessage(h)
    expect(() => b.receive(fixture('close'))).not.toThrow(); expect(h).toHaveBeenCalledTimes(1)
  })
})
