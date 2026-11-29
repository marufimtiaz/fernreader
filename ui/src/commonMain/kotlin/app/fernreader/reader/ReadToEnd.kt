package app.fernreader.reader

import app.fernreader.reader.bridge.FromWeb

/**
 * C-121: the progress stored for a location: 1 on the last page of the last section (the book was read to its end:
 * the library's "Finished"), else the location's fraction, which for a reflowed book is where the page starts and so
 * stays below 1 there. A PDF's last page is 1 already; scrolled mode has no page numbers and keeps its fraction.
 */
internal fun storedFraction(m: FromWeb.Relocate, sections: Int): Double =
    if (sections > 0 && m.sectionIndex == sections - 1 && m.pages > 0 && m.page >= m.pages) 1.0 else m.fraction
