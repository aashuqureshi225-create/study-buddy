package com.aashu.pocketagent

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Minimal, dependency-free OOXML writers (XLSX + PPTX) so exports work fully offline. */
object Office {
    private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
    private const val NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val NS_R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val NS_P = "http://schemas.openxmlformats.org/presentationml/2006/main"
    private const val REL = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val CT = "http://schemas.openxmlformats.org/package/2006/content-types"

    private fun esc(s: String): String = buildString {
        for (ch in s) when {
            ch == '&' -> append("&amp;"); ch == '<' -> append("&lt;"); ch == '>' -> append("&gt;"); ch == '"' -> append("&quot;")
            ch.code < 32 && ch != '\n' && ch != '\t' -> {}                       // illegal in XML 1.0
            else -> append(ch)
        }
    }

    private fun zip(block: (put: (String, String) -> Unit) -> Unit): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            block { name, content -> z.putNextEntry(ZipEntry(name)); z.write(content.toByteArray(Charsets.UTF_8)); z.closeEntry() }
        }
        return bos.toByteArray()
    }

    private fun col(i: Int): String { var n = i; var s = ""; while (n >= 0) { s = ('A' + n % 26) + s; n = n / 26 - 1 }; return s }
    private fun rels(vararg r: Triple<String, String, String>) =
        "$XML<Relationships xmlns=\"$REL\">" + r.joinToString("") { "<Relationship Id=\"${it.first}\" Type=\"$NS_R/${it.second}\" Target=\"${it.third}\"/>" } + "</Relationships>"

    // ---------------- XLSX ----------------
    fun xlsx(spec: JSONObject): ByteArray {
        val sheet = esc(spec.optString("sheet", "Sheet1").replace(Regex("[\\[\\]:*?/\\\\]"), " ").take(31).ifBlank { "Sheet1" })
        val rows = spec.optJSONArray("rows") ?: JSONArray()
        val num = Regex("^-?\\d+(\\.\\d+)?$")
        val sd = StringBuilder()
        for (r in 0 until rows.length()) {
            val row = rows.optJSONArray(r) ?: continue
            sd.append("<row r=\"${r + 1}\">")
            for (c in 0 until row.length()) {
                val v = row.opt(c)?.toString()?.takeIf { it != "null" } ?: ""
                val ref = "${col(c)}${r + 1}"
                if (v.isEmpty()) continue
                if (num.matches(v)) sd.append("<c r=\"$ref\"><v>$v</v></c>")
                else sd.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(v)}</t></is></c>")
            }
            sd.append("</row>")
        }
        return zip { put ->
            put("[Content_Types].xml", "$XML<Types xmlns=\"$CT\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/><Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>")
            put("_rels/.rels", rels(Triple("rId1", "officeDocument", "xl/workbook.xml")))
            put("xl/workbook.xml", "$XML<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"$NS_R\"><sheets><sheet name=\"$sheet\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>")
            put("xl/_rels/workbook.xml.rels", rels(Triple("rId1", "worksheet", "worksheets/sheet1.xml")))
            put("xl/worksheets/sheet1.xml", "$XML<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>$sd</sheetData></worksheet>")
        }
    }

    // ---------------- PPTX ----------------
    private const val GRP = "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>"

    private fun textBox(id: Int, name: String, x: Int, y: Int, w: Int, h: Int, paras: String) =
        "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"$name\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x=\"$x\" y=\"$y\"/><a:ext cx=\"$w\" cy=\"$h\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr><p:txBody><a:bodyPr wrap=\"square\"/><a:lstStyle/>$paras</p:txBody></p:sp>"

    private fun run(text: String, sz: Int, bold: Boolean, color: String) =
        "<a:r><a:rPr lang=\"en-US\" sz=\"$sz\" b=\"${if (bold) 1 else 0}\"><a:solidFill><a:srgbClr val=\"$color\"/></a:solidFill></a:rPr><a:t>${esc(text)}</a:t></a:r>"

    private fun slideXml(title: String, bullets: List<String>, theme: String): String {
        val (bg, fg, sub) = when (theme) { "clean" -> Triple("F8FAFC", "0F172A", "475569"); "indigo" -> Triple("0F1020", "F1F5F9", "A5B4FC"); else -> Triple("0E0F13", "E8EAED", "9AA0A6") }
        val t = textBox(2, "Title", 457200, 285750, 8229600, 857250, "<a:p>${run(title, 3200, true, fg)}</a:p>")
        val body = bullets.joinToString("") {
            "<a:p><a:pPr marL=\"285750\" indent=\"-285750\"><a:spcBef><a:spcPts val=\"600\"/></a:spcBef><a:buChar char=\"&#8226;\"/></a:pPr>${run(it, 2000, false, sub)}</a:p>"
        }.ifEmpty { "<a:p><a:endParaRPr lang=\"en-US\"/></a:p>" }
        val b = textBox(3, "Body", 457200, 1257300, 8229600, 3600450, body)
        return "$XML<p:sld xmlns:a=\"$NS_A\" xmlns:r=\"$NS_R\" xmlns:p=\"$NS_P\"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"$bg\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg><p:spTree>$GRP$t$b</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"
    }

    private fun theme(): String {
        val fill = "<a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>"
        val clr = listOf("dk2" to "44546A", "lt2" to "E7E6E6", "accent1" to "4472C4", "accent2" to "ED7D31", "accent3" to "A5A5A5", "accent4" to "FFC000", "accent5" to "5B9BD5", "accent6" to "70AD47", "hlink" to "0563C1", "folHlink" to "954F72")
            .joinToString("") { "<a:${it.first}><a:srgbClr val=\"${it.second}\"/></a:${it.first}>" }
        val font = "<a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/>"
        return "$XML<a:theme xmlns:a=\"$NS_A\" name=\"Office\"><a:themeElements><a:clrScheme name=\"Office\"><a:dk1><a:srgbClr val=\"000000\"/></a:dk1><a:lt1><a:srgbClr val=\"FFFFFF\"/></a:lt1>$clr</a:clrScheme>" +
            "<a:fontScheme name=\"Office\"><a:majorFont>$font</a:majorFont><a:minorFont>$font</a:minorFont></a:fontScheme>" +
            "<a:fmtScheme name=\"Office\"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst>" +
            "<a:lnStyleLst>${"<a:ln w=\"6350\">$fill</a:ln>".repeat(3)}</a:lnStyleLst>" +
            "<a:effectStyleLst>${"<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)}</a:effectStyleLst>" +
            "<a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"
    }

    fun pptx(spec: JSONObject): ByteArray {
        val deckTitle = spec.optString("title", "Presentation")
        val arr = spec.optJSONArray("slides") ?: JSONArray()
        val slides = mutableListOf<Pair<String, List<String>>>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val b = s.optJSONArray("bullets") ?: JSONArray()
            slides += s.optString("title", "Slide ${i + 1}") to (0 until b.length()).map { b.optString(it) }
        }
        if (slides.isEmpty()) slides += deckTitle to emptyList()
        val n = slides.size
        val ids = (1..n).joinToString("") { "<p:sldId id=\"${255 + it}\" r:id=\"rId${it + 1}\"/>" }
        val ov = (1..n).joinToString("") { "<Override PartName=\"/ppt/slides/slide$it.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>" }
        val master = "$XML<p:sldMaster xmlns:a=\"$NS_A\" xmlns:r=\"$NS_R\" xmlns:p=\"$NS_P\"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"FFFFFF\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg><p:spTree>$GRP</p:spTree></p:cSld><p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/><p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst></p:sldMaster>"
        val layout = "$XML<p:sldLayout xmlns:a=\"$NS_A\" xmlns:r=\"$NS_R\" xmlns:p=\"$NS_P\" type=\"blank\" preserve=\"1\"><p:cSld name=\"Blank\"><p:spTree>$GRP</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"
        return zip { put ->
            put("[Content_Types].xml", "$XML<Types xmlns=\"$CT\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/ppt/presentation.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml\"/><Override PartName=\"/ppt/slideMasters/slideMaster1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml\"/><Override PartName=\"/ppt/slideLayouts/slideLayout1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml\"/><Override PartName=\"/ppt/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>$ov</Types>")
            put("_rels/.rels", rels(Triple("rId1", "officeDocument", "ppt/presentation.xml")))
            put("ppt/presentation.xml", "$XML<p:presentation xmlns:a=\"$NS_A\" xmlns:r=\"$NS_R\" xmlns:p=\"$NS_P\"><p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst><p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx=\"9144000\" cy=\"5143500\"/><p:notesSz cx=\"6858000\" cy=\"9144000\"/></p:presentation>")
            val pr = mutableListOf(Triple("rId1", "slideMaster", "slideMasters/slideMaster1.xml"))
            for (i in 1..n) pr += Triple("rId${i + 1}", "slide", "slides/slide$i.xml")
            put("ppt/_rels/presentation.xml.rels", rels(*pr.toTypedArray()))
            put("ppt/slideMasters/slideMaster1.xml", master)
            put("ppt/slideMasters/_rels/slideMaster1.xml.rels", rels(Triple("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml"), Triple("rId2", "theme", "../theme/theme1.xml")))
            put("ppt/slideLayouts/slideLayout1.xml", layout)
            put("ppt/slideLayouts/_rels/slideLayout1.xml.rels", rels(Triple("rId1", "slideMaster", "../slideMasters/slideMaster1.xml")))
            put("ppt/theme/theme1.xml", theme())
            slides.forEachIndexed { i, (t, b) ->
                put("ppt/slides/slide${i + 1}.xml", slideXml(t, b, spec.optString("theme", "dark")))
                put("ppt/slides/_rels/slide${i + 1}.xml.rels", rels(Triple("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml")))
            }
        }
    }
}
