#!/usr/bin/env python3
"""C-131 test books: FB2 (plain, zipped, windows-1251), MOBI 6 and KF8 written from scratch, and the files the app must
refuse (DRM-flagged, KFX, Topaz, print replica) or survive (truncated, corrupt).

Usage: python3 -I tools/gen_ebooks.py OUT_DIR

Deterministic (fixed seeds, no timestamps), standard library only. Text is pseudo-English from a fixed word list with
planted search tokens: MARKERWORDFB (FB2, chapter 17), MARKERWORDMOBI (MOBI 6, chapter 17), MARKERWORDKF (KF8,
chapter 3). The binary layouts follow the PDB/MOBI/EXTH/INDX structures as foliate-js mobi.js reads them.
"""
import os
import random
import struct
import sys
import zipfile
import zlib

WORDS = ("the of and a to in is was he that it his her you as had with for she not at but be my on have him which by "
         "this all they so were from one would there their said we when me what if no been an could has more who about "
         "time out up into then some man its them now very only little over upon did any our like can after down should "
         "before must through house long way river garden letter morning evening window silence journey promise winter "
         "summer harbour lantern meadow quiet stranger carriage mountain kingdom whisper library candle orchard").split()


def words(rng, n):
    return " ".join(rng.choice(WORDS) for _ in range(n))


def sentence(rng):
    s = words(rng, rng.randint(8, 22))
    return s[0].upper() + s[1:] + "."


def paragraph(rng):
    return " ".join(sentence(rng) for _ in range(rng.randint(3, 7)))


def png(width, height, color):
    """A small RGB PNG: a vertical gradient of [color] (enough for a cover thumbnail)."""
    rows = []
    for y in range(height):
        f = 0.55 + 0.45 * y / max(1, height - 1)
        px = bytes(int(c * f) for c in color)
        rows.append(b"\x00" + px * width)
    raw = b"".join(rows)

    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))


def esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


# ---------------------------------------------------------------------------------------------------------------- FB2

def fb2(title, author, lang, chapters, token, token_chapter, seed, cover=True, series=None, paras=(14, 22)):
    rng = random.Random(seed)
    first, last = author.split(" ", 1)
    out = ['<?xml version="1.0" encoding="utf-8"?>',
           '<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">',
           "<description><title-info>", "<genre>prose_classic</genre>",
           f"<author><first-name>{esc(first)}</first-name><last-name>{esc(last)}</last-name></author>",
           f"<book-title>{esc(title)}</book-title>",
           "<annotation><p>A generated book for the reader's tests. It has chapters, a poem, a table and notes.</p></annotation>",
           f"<lang>{lang}</lang>"]
    if series:
        out.append(f'<sequence name="{esc(series[0])}" number="{series[1]}"/>')
    if cover:
        out.append('<coverpage><image l:href="#cover.png"/></coverpage>')
    out += ["</title-info>", "<document-info><author><nickname>gen_ebooks</nickname></author>",
            f"<id>fernreader-test-{seed}</id><version>1.0</version></document-info>", "</description>", "<body>",
            f"<title><p>{esc(title)}</p><p>{esc(author)}</p></title>",
            "<epigraph><p>" + esc(sentence(rng)) + "</p><text-author>Anonymous</text-author></epigraph>"]
    note = 0
    for c in range(1, chapters + 1):
        out.append(f'<section id="ch{c}"><title><p>Chapter {c}</p></title>')
        for p in range(rng.randint(*paras)):
            text = esc(paragraph(rng))
            if c == token_chapter and p == 2:
                text += f" The word {token} appears here once."
            if p == 1 and c % 3 == 0:
                note += 1
                text += f' <a l:href="#n{note}" type="note">[{note}]</a>'
            if p == 3:
                text = f"<emphasis>{esc(words(rng, 4))}</emphasis> " + text + f" <strong>{esc(words(rng, 3))}</strong>"
            out.append(f"<p>{text}</p>")
        if c == 2:
            out.append("<poem><title><p>A Short Poem</p></title><stanza>")
            out += [f"<v>{esc(sentence(rng))}</v>" for _ in range(4)]
            out.append("</stanza><text-author>Nobody</text-author></poem>")
        if c == 4:
            out.append('<table><tr><th>Name</th><th>Value</th></tr><tr><td>alpha</td><td align="right">1</td></tr></table>')
        if c == 5 and cover:
            out.append('<image l:href="#plate.png"/>')
        out.append("<empty-line/></section>")
    out.append("</body>")
    out.append('<body name="notes"><title><p>Notes</p></title>')
    for n in range(1, note + 1):
        out.append(f'<section id="n{n}"><title><p>{n}</p></title><p>Note {n}: {esc(sentence(rng))}</p></section>')
    out.append("</body>")
    if cover:
        import base64
        out.append('<binary id="cover.png" content-type="image/png">'
                   + base64.encodebytes(png(300, 450, (40, 110, 90))).decode("ascii") + "</binary>")
        out.append('<binary id="plate.png" content-type="image/png">'
                   + base64.encodebytes(png(600, 400, (150, 90, 40))).decode("ascii") + "</binary>")
    out.append("</FictionBook>")
    return "\n".join(out)


def write_zip(path, name, data):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(info, data)


# --------------------------------------------------------------------------------------------------------------- MOBI

def palmdoc_compress(data):
    """A valid PalmDOC stream: space+char pairs, literals, escaped runs for bytes >= 0x80 (and 0x00/0x01..0x08)."""
    out = bytearray()
    i = 0
    while i < len(data):
        b = data[i]
        if b == 0x20 and i + 1 < len(data) and 0x40 <= data[i + 1] <= 0x7f:
            out.append(data[i + 1] ^ 0x80)
            i += 2
        elif 0x09 <= b <= 0x7f:
            out.append(b)
            i += 1
        else:
            run = bytearray()
            while i < len(data) and len(run) < 8 and not (0x09 <= data[i] <= 0x7f):
                run.append(data[i])
                i += 1
            out.append(len(run))
            out += run
    return bytes(out)


def pdb(name, records):
    n = len(records)
    head = bytearray(78)
    head[0:len(name[:31])] = name[:31]
    head[60:68] = b"BOOKMOBI"
    struct.pack_into(">H", head, 76, n)
    offset = 78 + 8 * n + 2
    table = bytearray()
    for i, r in enumerate(records):
        table += struct.pack(">II", offset, (2 * i) & 0xffffff)
        offset += len(r)
    return bytes(head) + bytes(table) + b"\x00\x00" + b"".join(records)


def exth(records):
    body = b"".join(struct.pack(">II", t, 8 + len(v)) + v for t, v in records)
    length = 12 + len(body)
    pad = (4 - length % 4) % 4
    return b"EXTH" + struct.pack(">II", length + pad, len(records)) + body + b"\x00" * pad


def record0(*, text_length, text_records, compression, encryption, version, title, uid, first_resource, exth_recs,
            kf8=None, trailing=0, header_length=None):
    header_length = header_length or (264 if version >= 8 else 232)
    r = bytearray(16 + header_length)
    struct.pack_into(">HHIHHHH", r, 0, compression, 0, text_length, text_records, 4096, encryption, 0)
    r[16:20] = b"MOBI"
    struct.pack_into(">IIII", r, 20, header_length, 2, 65001, uid)
    struct.pack_into(">I", r, 36, version)
    struct.pack_into(">I", r, 108, first_resource)
    struct.pack_into(">II", r, 112, 0, 0)
    struct.pack_into(">I", r, 128, 0x40)
    r[95] = 9  # English
    struct.pack_into(">I", r, 240, trailing)
    struct.pack_into(">I", r, 244, 0xffffffff)
    if kf8:
        struct.pack_into(">II", r, 192, kf8.get("fdst", 0xffffffff), 0)
        struct.pack_into(">I", r, 248, kf8["frag"])
        struct.pack_into(">I", r, 252, kf8["skel"])
        struct.pack_into(">I", r, 260, 0xffffffff)
        if "ncx" in kf8:
            struct.pack_into(">I", r, 244, kf8["ncx"])  # MOBI header INDX: the contents (NCX) index
    ex = exth(exth_recs)
    title_bytes = title.encode("utf-8")
    struct.pack_into(">II", r, 84, len(r) + len(ex), len(title_bytes))
    tail = title_bytes + b"\x00\x00"
    return bytes(r) + ex + tail + b"\x00" * ((4 - len(tail) % 4) % 4)


def text_records(text, compress, trailing=0):
    recs = []
    for i in range(0, len(text), 4096):
        chunk = text[i:i + 4096]
        data = palmdoc_compress(chunk) if compress else chunk
        if trailing & 1:
            data += b"\x00"  # multibyte trailing entry: (0 & 3) + 1 = this byte
        recs.append(data)
    return recs


def mobi6(title, author, chapters, token, token_chapter, seed, cover=True, encryption=0, trailing=0, compress=True):
    rng = random.Random(seed)
    # Chapter bodies first; the contents page names each chapter's byte offset with a fixed-width filepos.
    bodies = []
    for c in range(1, chapters + 1):
        ps = []
        for p in range(rng.randint(12, 20)):
            t = esc(paragraph(rng))
            if c == token_chapter and p == 2:
                t += f" The word {token} appears here once."
            ps.append(f"<p>{t}</p>")
        img = '<p><img recindex="00002" /></p>' if (c == 3 and cover) else ""
        bodies.append(f'<h2>Chapter {c}</h2>{img}' + "".join(ps))
    head = '<html><head><guide><reference type="toc" title="Contents" filepos=TOCPOS000 /></guide></head><body>'
    toc = "<h1>Contents</h1>" + "".join(f'<p><a filepos=CH{c:03d}POSX>Chapter {c}</a></p>' for c in range(1, chapters + 1))
    pb = "<mbp:pagebreak/>"
    doc = head + f"<h1>{esc(title)}</h1><p>{esc(author)}</p>" + pb + toc
    for b in bodies:
        doc += pb + b
    doc += "</body></html>"
    # The placeholders are as wide as the 9-digit offsets that replace them, so no offset moves.
    text = doc.encode("utf-8")
    pos = {"TOCPOS000": text.index(b"<h1>Contents</h1>")}
    for c in range(1, chapters + 1):
        pos[f"CH{c:03d}POSX"] = text.index(f"<h2>Chapter {c}</h2>".encode())
    for k, v in pos.items():
        text = text.replace(k.encode(), f"{v:09d}".encode())
    recs = text_records(text, compress, trailing)
    resources = [png(300, 450, (60, 70, 140)), png(500, 300, (120, 60, 60))] if cover else []
    first_res = 1 + len(recs)
    ex = [(100, author.encode()), (503, title.encode()), (524, b"en"), (103, b"A generated <b>MOBI</b> book.")]
    if cover:
        ex.append((201, struct.pack(">I", 0)))
    r0 = record0(text_length=len(text), text_records=len(recs), compression=2 if compress else 1, encryption=encryption,
                 version=6, title=title, uid=seed, first_resource=first_res, exth_recs=ex, trailing=trailing)
    return pdb(title.encode()[:31], [r0] + recs + resources + [b"\xe9\x8e\r\n"])


def varlen(v):
    """Forward variable-length quantity as mobi.js getVarLen reads it: 7-bit groups, high bit on the last byte."""
    groups = [v & 0x7f]
    v >>= 7
    while v:
        groups.append(v & 0x7f)
        v >>= 7
    groups.reverse()
    groups[-1] |= 0x80
    return bytes(groups)


def indx(entries, tags, cncx=None):
    """An INDX index: header record (with TAGX), one data record, optional CNCX records. [tags]: (tag, numValues, mask)."""
    tagx = b"TAGX" + struct.pack(">II", 12 + 4 * (len(tags) + 1), 1) + b"".join(bytes(t) + b"\x00" for t in tags) + b"\x00\x00\x00\x01"
    hlen = 192
    header = bytearray(hlen)
    header[0:4] = b"INDX"
    struct.pack_into(">I", header, 4, hlen)
    struct.pack_into(">I", header, 24, 1)  # one data record
    struct.pack_into(">I", header, 28, 65001)
    struct.pack_into(">I", header, 36, len(entries))
    struct.pack_into(">I", header, 52, 1 if cncx else 0)
    head_rec = bytes(header) + tagx
    body = bytearray()
    offsets = []
    for name, control, values in entries:
        offsets.append(hlen + len(body))
        nb = name.encode()
        body += bytes([len(nb)]) + nb + bytes([control]) + b"".join(varlen(v) for v in values)
    idxt_off = hlen + len(body)
    data = bytearray(hlen)
    data[0:4] = b"INDX"
    struct.pack_into(">I", data, 4, hlen)
    struct.pack_into(">I", data, 20, idxt_off)
    struct.pack_into(">I", data, 24, len(entries))
    data_rec = bytes(data) + bytes(body) + b"IDXT" + b"".join(struct.pack(">H", o) for o in offsets)
    recs = [head_rec, data_rec]
    if cncx:
        recs.append(b"".join(varlen(len(s.encode())) + s.encode() for s in cncx))
    return recs


def kf8(title, author, chapters, token, token_chapter, seed, cover=True, encryption=0):
    rng = random.Random(seed)
    skel_html = ('<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>{t}</title>'
                 '</head><body aid="0"></body></html>')
    text = bytearray()
    skel_entries, frag_entries = [], []
    for c in range(1, chapters + 1):
        skel = skel_html.format(t=f"Chapter {c}").encode()
        ps = []
        for p in range(rng.randint(10, 16)):
            t = esc(paragraph(rng))
            if c == token_chapter and p == 2:
                t += f" The word {token} appears here once."
            ps.append(f"<p>{t}</p>")
        img = '<p><img src="kindle:embed:0002?mime=image/png" alt="plate"/></p>' if (c == 2 and cover) else ""
        frag = f'<div><h2>Chapter {c}</h2>{img}{"".join(ps)}</div>'.encode()
        start = len(text)
        insert = start + skel.index(b"</body>")
        text += skel + frag
        skel_entries.append((f"SKEL{c - 1:010d}", 0x05, [1, start, len(skel)]))
        frag_entries.append((f"{insert:010d}", 0x07, [0, c - 1, 0, len(frag)]))
    text = bytes(text)
    recs = text_records(text, True)
    skel_recs = indx(skel_entries, [(1, 1, 0x03), (6, 2, 0x0c)])
    frag_recs = indx(frag_entries, [(2, 1, 0x01), (4, 1, 0x02), (6, 2, 0x04)], cncx=["P-//*[@aid='0']"])
    # contents (NCX): one top-level entry per chapter, labelled from CNCX, pointing at its fragment (fid, offset 0)
    labels = [f"Chapter {c}" for c in range(1, chapters + 1)]
    label_at, at = [], 0
    for lb in labels:
        label_at.append(at)
        at += len(varlen(len(lb.encode()))) + len(lb.encode())
    ncx_entries = [(f"{c - 1:03d}", 0x1f, [skel_entries[c - 1][2][1], skel_entries[c - 1][2][2] + frag_entries[c - 1][2][3], label_at[c - 1], 0, c - 1, 0])
                   for c in range(1, chapters + 1)]
    ncx_recs = indx(ncx_entries, [(1, 1, 0x01), (2, 1, 0x02), (3, 1, 0x04), (4, 1, 0x08), (6, 2, 0x10)], cncx=labels)
    resources = [png(300, 450, (130, 40, 100)), png(400, 300, (40, 120, 140))] if cover else []
    base = 1 + len(recs)
    skel_at = base
    frag_at = base + len(skel_recs)
    ncx_at = frag_at + len(frag_recs)
    first_res = ncx_at + len(ncx_recs)
    ex = [(100, author.encode()), (503, title.encode()), (524, b"en")]
    if cover:
        ex.append((201, struct.pack(">I", 0)))
    r0 = record0(text_length=len(text), text_records=len(recs), compression=2, encryption=encryption, version=8,
                 title=title, uid=seed, first_resource=first_res, exth_recs=ex, kf8={"skel": skel_at, "frag": frag_at, "ncx": ncx_at})
    return pdb(title.encode()[:31], [r0] + recs + skel_recs + frag_recs + ncx_recs + resources + [b"\xe9\x8e\r\n"])


def set_encryption(data, value):
    """The PalmDOC header's encryption field of record 0."""
    off = struct.unpack(">I", data[78:82])[0]
    b = bytearray(data)
    struct.pack_into(">H", b, off + 12, value)
    return bytes(b)


def print_replica(seed):
    """A MOBI container whose first text record is a print replica header (`%MOP`)."""
    body = b"%MOP" + b"\x00" * 60 + b"%PDF-1.4\n% not a real pdf\n"
    ex = [(100, b"Replica Author"), (503, b"Print Replica Book")]
    r0 = record0(text_length=len(body), text_records=1, compression=1, encryption=0, version=6,
                 title="Print Replica Book", uid=seed, first_resource=2, exth_recs=ex)
    return pdb(b"Print Replica Book", [r0, body, b"\xe9\x8e\r\n"])


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)

    def put(name, data):
        with open(os.path.join(out, name), "wb") as f:
            f.write(data)

    # FB2: ~1 MB plain, the same book smaller as .fbz and .fb2.zip, a windows-1251 one, and broken ones
    big = fb2("The Generated Chronicle", "Ada Fernley", "en", 100, "MARKERWORDFB", 17, 131,
              series=("Generated Tales", 2), paras=(20, 28))
    put("generated-fb2.fb2", big.encode("utf-8"))
    small = fb2("A Small Zipped Tale", "Basil Quill", "en", 8, "MARKERWORDFBZ", 5, 132)
    write_zip(os.path.join(out, "generated-fbz.fbz"), "small-tale.fb2", small.encode("utf-8"))
    write_zip(os.path.join(out, "generated-fb2zip.fb2.zip"), "small-tale-2.fb2",
              fb2("Another Zipped Tale", "Cora Lind", "en", 6, "MARKERWORDFBZIP", 3, 133).encode("utf-8"))
    ru = fb2("Тихая гавань", "Анна Петрова", "ru", 5, "МАРКЕРСЛОВО", 2, 134, cover=False)
    put("generated-cp1251.fb2", ru.replace('encoding="utf-8"', 'encoding="windows-1251"').encode("cp1251"))
    put("broken-not-wellformed.fb2", small.replace("</section>", "", 3).encode("utf-8"))
    put("broken-no-body.fb2", small[:small.index("<body>")].encode("utf-8") + b"</FictionBook>")
    put("broken-entity.fb2", small.replace("Chapter 2", "Chapter&nbsp;2").encode("utf-8"))
    put("broken-notzip.fbz", b"this is not a zip archive at all\n")

    # MOBI 6 (~1 MB of text, PalmDOC), KF8, and the refused and damaged variants
    m6 = mobi6("The Generated Voyage", "Edmund Hale", 190, "MARKERWORDMOBI", 17, 6131)
    put("generated-mobi6.mobi", m6)
    put("generated-mobi6-small.mobi", mobi6("A Small Voyage", "Fay Moss", 6, "MARKERWORDSMALL", 2, 6132, trailing=1))
    k8 = kf8("The Generated Atlas", "Greta Vale", 12, "MARKERWORDKF", 3, 8131)
    put("generated-kf8.azw3", k8)
    put("drm-mobi6.azw", set_encryption(mobi6("Locked Voyage", "Hal Key", 4, "X", 1, 6133), 2))
    put("drm-kf8.azw3", set_encryption(kf8("Locked Atlas", "Ida Key", 3, "X", 1, 8133), 1))
    put("kfx-drmion.kfx", b"\xeaDRMION\xee" + bytes(random.Random(1).getrandbits(8) for _ in range(2048)))
    put("kfx-container.azw", b"CONT\x02\x00" + bytes(random.Random(2).getrandbits(8) for _ in range(2048)))
    put("topaz.azw1", b"TPZ0" + bytes(random.Random(3).getrandbits(8) for _ in range(2048)))
    put("print-replica.azw4", print_replica(6134))
    put("broken-truncated.mobi", m6[: len(m6) // 3])
    put("broken-header.mobi", m6[:78 + 8 * 3] + b"\x00" * 64)
    corrupt = bytearray(m6)
    rng = random.Random(4)
    for _ in range(400):
        corrupt[rng.randrange(78 + 200, len(corrupt))] = rng.getrandbits(8)
    put("broken-corrupt.mobi", bytes(corrupt))
    put("broken-notmobi.mobi", b"plain text with a .mobi name\n" * 4)


if __name__ == "__main__":
    main()
