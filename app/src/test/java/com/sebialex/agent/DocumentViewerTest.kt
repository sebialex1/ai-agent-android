package com.sebialex.agent

import com.sebialex.agent.domain.tools.DocumentTools
import com.sebialex.agent.ui.files.FileKind
import com.sebialex.agent.ui.files.typeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Office documents in the file viewer: .docx/.pptx/.xlsx/.pdf/.rtf/ODF files are recognized as
 * DOCUMENT kind (so tapping one shows extracted text, not the raw ZIP bytes), their labels read
 * like the app speaks, and [DocumentTools.extractText] \u2014 the viewer's source \u2014 returns the plain
 * text without the tool header.
 */
class DocumentViewerTest {

    @Test fun officeAndPdfFilesAreDocumentsNotText() {
        for (name in listOf("report.docx", "deck.pptx", "budget.xlsx", "brief.pdf", "notes.rtf", "paper.odt", "slides.odp", "sheet.ods")) {
            assertEquals(name, FileKind.DOCUMENT, FileKind.of(name))
        }
        assertEquals(FileKind.TEXT, FileKind.of("notes.txt"))
        assertEquals(FileKind.TEXT, FileKind.of("App.kt"))
        assertEquals(FileKind.IMAGE, FileKind.of("pic.png"))
    }

    @Test fun viewerLabelsSpeakHuman() {
        assertEquals("Word document", typeLabel("report.docx", FileKind.DOCUMENT))
        assertEquals("PowerPoint deck", typeLabel("deck.pptx", FileKind.DOCUMENT))
        assertEquals("Excel workbook", typeLabel("budget.xlsx", FileKind.DOCUMENT))
        assertEquals("PDF document", typeLabel("brief.pdf", FileKind.DOCUMENT))
        assertEquals("Rich text", typeLabel("notes.rtf", FileKind.DOCUMENT))
        assertEquals("OpenDocument", typeLabel("paper.odt", FileKind.DOCUMENT))
    }

    @Test fun extractionForTheViewerIsPlainTextWithoutTheToolHeader() {
        val tmp = java.nio.file.Files.createTempDirectory("docview").toFile()
        val f = java.io.File(tmp, "x.docx")
        f.writeBytes(ByteArray(0)) // replaced below; extractText fails on it if left empty
        // A minimal real docx: reuse the same construction the tool tests round-trip through.
        val docx = DocumentViewer_createDocx("Hello there.\n\nSecond paragraph.")
        f.writeBytes(docx)
        val text = DocumentTools.extractText(f)
        assertTrue(text, text.startsWith("Hello there."))
        assertTrue(text, "extracted text:" !in text) // no tool header in the viewer's source
        // The tool-facing extract still carries its header for read_file.
        assertTrue(DocumentTools.extract(f).startsWith("Word document (.docx)"))
        tmp.deleteRecursively()
    }

    /** A tiny but valid .docx (ZIP + document.xml), built like DocumentTools writes them. */
    private fun DocumentViewer_createDocx(text: String): ByteArray {
        val paras = text.split("\n\n").joinToString("") {
            "<w:p><w:r><w:t>" + it.replace("&", "&amp;").replace("<", "&lt;") + "</w:t></w:r></w:p>"
        }
        val documentXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:body>$paras</w:body></w:document>"
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("[Content_Types].xml"))
            zip.write(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>".toByteArray(),
            )
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
            zip.write(documentXml.toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }
}
