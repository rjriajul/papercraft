package org.papercraft

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatsTest {
    @Test fun newFormatsHaveTheirOwnTypeLabel() {
        assertEquals("RTF document", typeLabel("rtf"))
        assertEquals("XML file", typeLabel("xml"))
        assertEquals("Print file", typeLabel("prn"))
        assertEquals("dBASE table", typeLabel("dbf"))
        assertEquals("DIF file", typeLabel("dif"))
    }

    @Test fun otherTypesFallBackToCategoryOrExtension() {
        assertEquals("Document", typeLabel("docx"))
        assertEquals("Spreadsheet", typeLabel("xlsx"))
        assertEquals("Presentation", typeLabel("pptx"))
        assertEquals("Picture", typeLabel("png"))
        assertEquals("ZIP file", typeLabel("zip"))
        assertEquals("File", typeLabel(""))
    }

    @Test fun homeHintNamesTheNewFormats() {
        for (noun in listOf("RTF document", "dBASE table", "DIF file", "print file")) assertTrue(noun, noun in openableHint)
        assertTrue(openableHint.startsWith("a document, "))
        assertTrue(openableHint.endsWith(", saved web page or email"))
    }

    @Test fun typeComesFromTheNameThenTheMimeType() {
        assertEquals("docx", extOf("Report.DOCX", "application/octet-stream", null))
        // A dot in the name is not an extension unless we know it.
        assertEquals("pdf", extOf("Invoice v1.2", "application/pdf", "pdf"))
        assertEquals("docx", extOf("Mr. Smith CV", "application/x", "docx"))
        // Text we have no viewer for still opens as text.
        assertEquals("txt", extOf("app.log", "text/plain", "txt"))
        assertEquals("txt", extOf("notes.md", "text/markdown", "md"))
        assertEquals("eml", extOf("mail.eml", "message/rfc822", "eml"))
        assertEquals("2", extOf("Invoice v1.2", null, null))
        assertEquals("", extOf("README", null, null))
    }
}
