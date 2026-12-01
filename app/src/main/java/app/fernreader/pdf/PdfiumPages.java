package app.fernreader.pdf;

import io.legere.pdfiumandroid.PdfPage;
import io.legere.pdfiumandroid.core.unlocked.PdfPageU;

/**
 * C-132 (5): the binding's unlocked page behind a {@link PdfPage}, for its native page and document handles. The getter
 * is Kotlin-internal to io.legere:pdfiumandroid (pinned 2.0.3), which Kotlin code may not call but Java may; the
 * instrumented link tests fail if a binding update renames it.
 */
final class PdfiumPages {
    private PdfiumPages() {}

    static PdfPageU unlocked(PdfPage page) {
        return page.getPage$pdfiumandroid();
    }
}
