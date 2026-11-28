package app.fernreader.core.data

import kotlin.test.Test
import kotlin.test.assertEquals

class LocatorOrderTest {
    @Test fun cfis_keep_cfi_order_and_pdf_locators_keep_page_then_char_order() {
        val cfis = listOf("epubcfi(/6/2!/4/2/1:0)", "epubcfi(/6/2!/4/2/1:10)", "epubcfi(/6/4!/4)")
        assertEquals(cfis, cfis.reversed().sortedWith(LocatorOrder))
        val pdfs = listOf("pdf:p=1;c=0-4", "pdf:p=1;c=9-3:2", "pdf:p=2;z=1.0;x=0;y=0", "pdf:p=10;c=5-6")
        assertEquals(pdfs, pdfs.reversed().sortedWith(LocatorOrder))
        assertEquals(listOf("pdf:p=3", "epubcfi(/6/2)"), listOf("epubcfi(/6/2)", "pdf:p=3").sortedWith(LocatorOrder))
    }
}
