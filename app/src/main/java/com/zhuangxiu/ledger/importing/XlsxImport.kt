package com.zhuangxiu.ledger.importing

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** 读取 OOXML 单元格的值。忽略图片、样式和宏，不执行公式或加载外部资源。 */
internal object XlsxImport {
    private const val MAX_COMPRESSION_RATIO = 100L
    private const val RATIO_CHECK_THRESHOLD = 1L * 1024 * 1024
    private const val PUSHBACK_MARGIN = 512L

    fun read(bytes: ByteArray): List<ImportSheet> {
        val files = mutableMapOf<String, ByteArray>()
        var remaining = MAX_FILE * 3L
        val counting = CountingInputStream(bytes.inputStream())
        try {
            ZipInputStream(counting).use { zip ->
                var count = 0
                val discardBuffer = ByteArray(8192)
                val xmlBuffer = ByteArray(8192)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(++count <= 256) { "XLSX 包含过多文件" }
                    val name = entry.name
                    val isNeededXml = name.startsWith("xl/") && (name.endsWith(".xml") || name.endsWith(".rels"))
                    val compressedStart = counting.bytesRead
                    if (!isNeededXml) {
                        var entryBytes = 0L
                        while (true) {
                            val read = zip.read(discardBuffer)
                            if (read < 0) break
                            entryBytes += read
                            remaining -= read
                            require(remaining >= 0) { "文件或解压后的内容过大" }
                            checkRatio(entryBytes, entry.compressedSize, counting.bytesRead - compressedStart)
                        }
                    } else {
                        val output = ByteArrayOutputStream()
                        var entryBytes = 0L
                        while (true) {
                            val read = zip.read(xmlBuffer)
                            if (read < 0) break
                            entryBytes += read
                            remaining -= read
                            require(entryBytes <= MAX_FILE && remaining >= 0) { "文件或解压后的内容过大" }
                            checkRatio(entryBytes, entry.compressedSize, counting.bytesRead - compressedStart)
                            output.write(xmlBuffer, 0, read)
                        }
                        checkRatio(entryBytes, entry.compressedSize, counting.bytesRead - compressedStart)
                        require(files.put(name, output.toByteArray()) == null) { "XLSX 包含重复文件" }
                    }
                    zip.closeEntry()
                }
            }
        } catch (error: IllegalArgumentException) {
            throw error
        } catch (_: ZipException) {
            throw IllegalArgumentException("无法读取 XLSX 压缩包，请确认文件未损坏")
        } catch (_: java.io.IOException) {
            throw IllegalArgumentException("读取 XLSX 文件失败，请确认文件未损坏")
        }

        val book = requireNotNull(files.remove("xl/workbook.xml")) { "文件不是有效的 XLSX 工作簿" }
        val relations = requireNotNull(files.remove("xl/_rels/workbook.xml.rels")) { "XLSX 缺少工作表关联" }
        val paths = mutableMapOf<String, String>()
        xml(relations) { token ->
            if (token.eventType == XmlPullParser.START_TAG && token.name == "Relationship" &&
                token.attr("TargetMode") != "External" && token.attr("Type").endsWith("/worksheet")) {
                val target = token.attr("Target")
                if ('\\' !in target) {
                    val rawPath = if (target.startsWith('/')) target.removePrefix("/") else "xl/$target"
                    val segments = rawPath.split('/')
                    if (".." !in segments) {
                        val normalized = segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
                        if (normalized.startsWith("xl/worksheets/")) paths[token.attr("Id")] = normalized
                    }
                }
            }
        }
        val sheets = mutableListOf<Pair<String, String>>()
        var date1904 = false
        xml(book) { token ->
            if (token.eventType == XmlPullParser.START_TAG) when (token.name) {
                "workbookPr" -> date1904 = token.attr("date1904") in listOf("1", "true")
                "sheet" -> paths[token.attr("id")]?.let { sheets += token.attr("name") to it }
            }
        }
        require(sheets.size in 1..20) { "找不到工作表，或工作表数量超过 20" }
        val strings = files.remove("xl/sharedStrings.xml")?.let(::sharedStrings).orEmpty()
        var rowsLeft = MAX_ROWS + 100
        return sheets.map { (name, path) ->
            val sheetBytes = requireNotNull(files.remove(path)) { "XLSX 缺少工作表 $name" }
            val rows = sheetRows(sheetBytes, strings, rowsLeft)
            rowsLeft -= rows.size
            ImportSheet(name, rows, excel = true, date1904 = date1904)
        }.filter { it.rows.any { row -> row.cells.size >= 2 } }.also {
            require(it.isNotEmpty()) { "XLSX 中没有可读表格" }
        }
    }

    private fun checkRatio(entryBytes: Long, compressedHeader: Long, streamDelta: Long) {
        if (entryBytes < RATIO_CHECK_THRESHOLD) return
        val observed = maxOf(
            if (compressedHeader > 0) compressedHeader else 0L,
            streamDelta,
            PUSHBACK_MARGIN,
        )
        require(entryBytes / observed <= MAX_COMPRESSION_RATIO) { "XLSX 文件压缩率异常，已拒绝读取" }
    }

    private fun sharedStrings(bytes: ByteArray): List<String> {
        val result = mutableListOf<String>()
        val value = StringBuilder()
        var inItem = false
        var inText = false
        var phonetic = false
        xml(bytes) { token ->
            when (token.eventType) {
                XmlPullParser.START_TAG -> when (token.name) {
                    "si" -> {
                        inItem = true
                        value.clear()
                    }
                    "rPh" -> if (inItem) phonetic = true
                    "t" -> if (inItem) inText = !phonetic
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> if (inText) append(value, token.text)
                XmlPullParser.END_TAG -> when (token.name) {
                    "t" -> inText = false
                    "rPh" -> phonetic = false
                    "si" -> if (inItem) {
                        inItem = false
                        inText = false
                        require(result.size < MAX_ROWS * 5) { "XLSX 共享文本过多" }
                        result += value.toString()
                    }
                }
            }
        }
        return result
    }

    private fun sheetRows(bytes: ByteArray, strings: List<String>, limit: Int): List<SheetRow> {
        val rows = mutableListOf<SheetRow>()
        val row = mutableListOf<String>()
        val value = StringBuilder()
        var number = 0
        var column = 0
        var type = ""
        var inRow = false
        var inCell = false
        var formula = false
        var readingValue = false
        var phonetic = false
        xml(bytes) { token ->
            when (token.eventType) {
                XmlPullParser.START_TAG -> when (token.name) {
                    "row" -> {
                        inRow = true
                        inCell = false
                        readingValue = false
                        row.clear()
                        val explicit = token.attr("r").toIntOrNull()
                        number = if (explicit != null && explicit > number) explicit else number + 1
                    }
                    "c" -> if (inRow) {
                        inCell = true
                        readingValue = false
                        val reference = token.attr("r").takeWhile { it in 'A'..'Z' }
                        require(reference.length <= 3) { "XLSX 单元格位置无效" }
                        column = if (reference.isEmpty()) row.size else reference.fold(0) { acc, char -> acc * 26 + (char - 'A') + 1 } - 1
                        type = token.attr("t")
                        value.clear()
                        formula = false
                    }
                    "f" -> if (inCell) formula = true
                    "rPh" -> if (inCell) phonetic = true
                    "v", "t" -> if (inCell) readingValue = !phonetic
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> if (inCell && readingValue) append(value, token.text)
                XmlPullParser.END_TAG -> when (token.name) {
                    "v", "t" -> readingValue = false
                    "rPh" -> phonetic = false
                    "c" -> if (inCell) {
                        inCell = false
                        readingValue = false
                        if (value.isNotEmpty() || formula) {
                            require(column in 0 until MAX_COLUMNS) { "第 $number 行的列数过多" }
                            while (row.size <= column) row += ""
                            row[column] = when {
                                formula || type == "e" -> "\u0000"
                                type == "s" -> strings.getOrNull(value.toString().toIntOrNull() ?: -1)
                                    ?: throw IllegalArgumentException("XLSX 共享文本索引无效")
                                else -> value.toString()
                            }
                        }
                    }
                    "row" -> if (inRow) {
                        inRow = false
                        inCell = false
                        readingValue = false
                        if (row.any(String::isNotBlank)) {
                            require(rows.size < limit) { "工作簿最多支持 $MAX_ROWS 笔账单" }
                            rows += SheetRow(number, row.toList())
                        }
                    }
                }
            }
        }
        return rows
    }

    private fun append(target: StringBuilder, text: String?) {
        requireNotNull(text) { "XLSX 含有无法识别的字符实体" }
        require(target.length + text.length <= MAX_CELL) { "XLSX 单元格过长" }
        target.append(text)
    }

    private fun XmlPullParser.attr(name: String): String =
        (0 until attributeCount).firstOrNull { getAttributeName(it) == name }?.let(::getAttributeValue).orEmpty()

    private fun xml(bytes: ByteArray, handle: (XmlPullParser) -> Unit) {
        try {
            val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(bytes.inputStream(), null)
            while (parser.nextToken() != XmlPullParser.END_DOCUMENT) {
                require(parser.eventType != XmlPullParser.DOCDECL) { "XLSX XML 含有不支持的文档声明" }
                handle(parser)
            }
        } catch (error: IllegalArgumentException) {
            throw error
        } catch (_: XmlPullParserException) {
            throw IllegalArgumentException("XLSX 内容格式有误，无法解析")
        }
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b != -1) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }

        override fun skip(n: Long): Long {
            val s = super.skip(n)
            if (s > 0) bytesRead += s
            return s
        }
    }
}
