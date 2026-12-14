package com.jianji.ledger.data

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParser
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToLong

object XlsxSheetReader {

    const val MAX_ENTRY_BYTES = 25 * 1024 * 1024
    const val MAX_ARCHIVE_UNCOMPRESSED_BYTES = 50 * 1024 * 1024
    const val MAX_ARCHIVE_ENTRIES = 100
    const val MAX_ROWS = 50_000

    private val builtInDateFormatIds = (14..22).toSet() + (45..47).toSet()

    fun isZipSignature(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    /**
     * Inspects ZIP Local File Header at offset 0 and Central Directory headers (if present)
     * for bit 0 (encrypted entry flag).
     */
    fun isZipEncrypted(bytes: ByteArray): Boolean {
        if (!isZipSignature(bytes) || bytes.size < 30) return false
        val firstFlag = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
        if ((firstFlag and 0x01) != 0) return true

        // Walk Central Directory from End of Central Directory (PK\x05\x06) if available
        val minEocdOffset = (bytes.size - 22 - 65535).coerceAtLeast(0)
        var eocdOffset = -1
        for (i in (bytes.size - 22) downTo minEocdOffset) {
            if (bytes[i] == 0x50.toByte() &&
                bytes[i + 1] == 0x4B.toByte() &&
                bytes[i + 2] == 0x05.toByte() &&
                bytes[i + 3] == 0x06.toByte()
            ) {
                eocdOffset = i
                break
            }
        }
        if (eocdOffset >= 0) {
            val cdSize = readLeInt(bytes, eocdOffset + 12)
            val cdOffset = readLeInt(bytes, eocdOffset + 16)
            if (cdOffset >= 0 && cdSize > 0 && cdOffset.toLong() + cdSize.toLong() <= bytes.size.toLong()) {
                var pos = cdOffset
                val end = cdOffset + cdSize
                while (pos + 46 <= end) {
                    if (bytes[pos] != 0x50.toByte() ||
                        bytes[pos + 1] != 0x4B.toByte() ||
                        bytes[pos + 2] != 0x01.toByte() ||
                        bytes[pos + 3] != 0x02.toByte()
                    ) {
                        break
                    }
                    val cdFlag = (bytes[pos + 8].toInt() and 0xFF) or ((bytes[pos + 9].toInt() and 0xFF) shl 8)
                    if ((cdFlag and 0x01) != 0) return true
                    val nameLen = readLeShort(bytes, pos + 28)
                    val extraLen = readLeShort(bytes, pos + 30)
                    val commentLen = readLeShort(bytes, pos + 32)
                    pos += 46 + nameLen + extraLen + commentLen
                }
            }
        }
        return false
    }

    fun isXlsxArchive(bytes: ByteArray): Boolean {
        if (!isZipSignature(bytes) || isZipEncrypted(bytes)) return false
        var hasContentTypes = false
        var hasWorkbookOrSheet = false
        var entryCount = 0
        var totalUncompressed = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ARCHIVE_ENTRIES) {
                    throw IllegalStateException("ZIP 条目数量超过限制")
                }
                val remaining = MAX_ARCHIVE_UNCOMPRESSED_BYTES - totalUncompressed
                if (remaining < 0) throw IllegalStateException("ZIP 解压总量超过限制")
                totalUncompressed += skipEntryBounded(zis, minOf(MAX_ENTRY_BYTES, remaining))
                val name = normalizeEntryName(entry.name)
                if (name == "[Content_Types].xml") hasContentTypes = true
                if (name == "xl/workbook.xml" || name.startsWith("xl/worksheets/")) {
                    hasWorkbookOrSheet = true
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return hasContentTypes && hasWorkbookOrSheet
    }

    fun readFirstSheet(xlsxBytes: ByteArray): List<List<String>> {
        val entries = mutableMapOf<String, ByteArray>()
        var entryCount = 0
        var totalUncompressed = 0
        ZipInputStream(ByteArrayInputStream(xlsxBytes)).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ARCHIVE_ENTRIES) {
                    throw IllegalStateException("XLSX 条目数量超过限制")
                }
                val remaining = MAX_ARCHIVE_UNCOMPRESSED_BYTES - totalUncompressed
                if (remaining < 0) throw IllegalStateException("XLSX 解压总量超过限制")
                val limit = minOf(MAX_ENTRY_BYTES, remaining)
                val name = normalizeEntryName(entry.name)
                if (!entry.isDirectory && isRelevantXlsxEntry(name)) {
                    val entryBytes = readEntryBounded(zis, limit)
                    totalUncompressed += entryBytes.size
                    entries[name] = entryBytes
                } else {
                    totalUncompressed += skipEntryBounded(zis, limit)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val sharedStrings = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val dateStyleIndices = entries["xl/styles.xml"]?.let { parseDateStyleIndices(it) } ?: emptySet()

        val firstSheetPath = resolveFirstSheetPath(entries)
            ?: entries.keys.filter { it.startsWith("xl/worksheets/") && it.endsWith(".xml") }
                .sorted()
                .firstOrNull()
            ?: return emptyList()

        val sheetBytes = entries[firstSheetPath] ?: return emptyList()
        return parseWorksheet(sheetBytes, sharedStrings, dateStyleIndices)
    }

    private fun isRelevantXlsxEntry(name: String): Boolean {
        return name == "xl/sharedStrings.xml" ||
            name == "xl/styles.xml" ||
            name == "xl/workbook.xml" ||
            name == "xl/_rels/workbook.xml.rels" ||
            (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))
    }

    private fun normalizeEntryName(raw: String): String =
        raw.replace('\\', '/').trimStart('/')

    internal fun readEntryBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("ZIP 条目解压后超过大小限制")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    internal fun skipEntryBounded(input: InputStream, maxBytes: Int): Int {
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("ZIP 条目解压后超过大小限制")
            }
        }
        return total
    }

    private fun createSafeSaxParser(): SAXParser {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        val features = listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false
        )
        for ((feature, value) in features) {
            runCatching { factory.setFeature(feature, value) }
        }
        val parser = factory.newSAXParser()
        runCatching {
            parser.xmlReader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        }
        return parser
    }

    private fun parseXml(bytes: ByteArray, handler: DefaultHandler) {
        val parser = createSafeSaxParser()
        val source = InputSource(ByteArrayInputStream(bytes))
        parser.parse(source, handler)
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val result = ArrayList<String>(256)
        parseXml(bytes, object : DefaultHandler() {
            private var inSi = false
            private var inRPh = false
            private var inT = false
            private val siBuf = StringBuilder()
            private val tBuf = StringBuilder()

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                InputSource(StringReader(""))

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                when (stripNs(qName)) {
                    "si" -> {
                        inSi = true
                        siBuf.setLength(0)
                    }
                    "rPh" -> if (inSi) inRPh = true
                    "t" -> if (inSi && !inRPh) {
                        inT = true
                        tBuf.setLength(0)
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inSi && !inRPh && inT) {
                    tBuf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                when (stripNs(qName)) {
                    "t" -> if (inSi && !inRPh && inT) {
                        siBuf.append(tBuf)
                        inT = false
                    }
                    "rPh" -> inRPh = false
                    "si" -> if (inSi) {
                        result.add(siBuf.toString())
                        inSi = false
                    }
                }
            }
        })
        return result
    }

    private fun parseDateStyleIndices(bytes: ByteArray): Set<Int> {
        val customDateNumFmtIds = HashSet<Int>()
        val dateStyleIndices = HashSet<Int>()
        parseXml(bytes, object : DefaultHandler() {
            private var inCellXfs = false
            private var xfIndex = 0

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                InputSource(StringReader(""))

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                when (stripNs(qName)) {
                    "numFmt" -> {
                        val id = attributes?.getValue("numFmtId")?.toIntOrNull() ?: return
                        val code = attributes.getValue("formatCode").orEmpty()
                        if (isDateFormatCode(code)) {
                            customDateNumFmtIds.add(id)
                        }
                    }
                    "cellXfs" -> {
                        inCellXfs = true
                        xfIndex = 0
                    }
                    "xf" -> if (inCellXfs) {
                        val numFmtId = attributes?.getValue("numFmtId")?.toIntOrNull()
                        if (numFmtId != null && (numFmtId in builtInDateFormatIds || numFmtId in customDateNumFmtIds)) {
                            dateStyleIndices.add(xfIndex)
                        }
                        xfIndex++
                    }
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                if (stripNs(qName) == "cellXfs") {
                    inCellXfs = false
                }
            }
        })
        return dateStyleIndices
    }

    private fun isDateFormatCode(rawCode: String): Boolean {
        if (rawCode.isBlank()) return false
        val cleaned = rawCode
            .replace(Regex("\"[^\"]*\""), "")
            .replace(Regex("\\[[^\\]]*]"), "")
            .replace(Regex("\\\\."), "")
        if (cleaned.contains('¥') || cleaned.contains('￥') || cleaned.contains('$') || cleaned.contains('€')) {
            return false
        }
        val lower = cleaned.lowercase(Locale.ROOT)
        return lower.contains('y') || lower.contains('d') || (lower.contains('m') && lower.contains('h'))
    }

    private fun resolveFirstSheetPath(entries: Map<String, ByteArray>): String? {
        val workbookBytes = entries["xl/workbook.xml"] ?: return null
        val relsBytes = entries["xl/_rels/workbook.xml.rels"]

        var firstRelId: String? = null
        parseXml(workbookBytes, object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                InputSource(StringReader(""))

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                if (stripNs(qName) == "sheet" && firstRelId == null && attributes != null) {
                    firstRelId = findAttr(attributes, "r:id") ?: findAttr(attributes, "id")
                }
            }
        })

        if (firstRelId != null && relsBytes != null) {
            var target: String? = null
            parseXml(relsBytes, object : DefaultHandler() {
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                    InputSource(StringReader(""))

                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                    if (stripNs(qName) == "Relationship" && target == null && attributes != null) {
                        val id = findAttr(attributes, "Id")
                        if (id == firstRelId) {
                            target = findAttr(attributes, "Target")
                        }
                    }
                }
            })
            val rawTarget = target
            if (!rawTarget.isNullOrBlank()) {
                val normalized = rawTarget.replace('\\', '/').trimStart('/')
                val fullPath = if (normalized.startsWith("xl/")) normalized else "xl/$normalized"
                if (entries.containsKey(fullPath)) return fullPath
            }
        }

        return if (entries.containsKey("xl/worksheets/sheet1.xml")) {
            "xl/worksheets/sheet1.xml"
        } else {
            null
        }
    }

    private fun parseWorksheet(
        bytes: ByteArray,
        sharedStrings: List<String>,
        dateStyleIndices: Set<Int>
    ): List<List<String>> {
        val rows = ArrayList<List<String>>(256)
        parseXml(bytes, object : DefaultHandler() {
            private var inRow = false
            private var inCell = false
            private var inV = false
            private var inIs = false
            private var inRPh = false
            private var inInlineT = false

            private val currentRow = ArrayList<String>(16)
            private var currentColIdx = 0
            private var cellType = ""
            private var cellStyleIdx = -1

            private val valueBuf = StringBuilder()
            private val inlineBuf = StringBuilder()

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                InputSource(StringReader(""))

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                when (stripNs(qName)) {
                    "row" -> {
                        if (rows.size >= MAX_ROWS) return
                        inRow = true
                        currentRow.clear()
                    }
                    "c" -> if (inRow) {
                        inCell = true
                        cellType = attributes?.getValue("t").orEmpty()
                        cellStyleIdx = attributes?.getValue("s")?.toIntOrNull() ?: -1
                        val ref = attributes?.getValue("r").orEmpty()
                        currentColIdx = parseColumnIndex(ref) ?: currentRow.size
                        valueBuf.setLength(0)
                        inlineBuf.setLength(0)
                    }
                    "v" -> if (inCell) {
                        inV = true
                        valueBuf.setLength(0)
                    }
                    "is" -> if (inCell) {
                        inIs = true
                        inlineBuf.setLength(0)
                    }
                    "rPh" -> if (inIs) {
                        inRPh = true
                    }
                    "t" -> if (inIs && !inRPh) {
                        inInlineT = true
                        valueBuf.setLength(0)
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inV || (inIs && !inRPh && inInlineT)) {
                    valueBuf.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                when (stripNs(qName)) {
                    "v" -> inV = false
                    "t" -> if (inIs && !inRPh && inInlineT) {
                        inlineBuf.append(valueBuf)
                        inInlineT = false
                    }
                    "rPh" -> inRPh = false
                    "is" -> inIs = false
                    "c" -> if (inCell) {
                        val rawVal = valueBuf.toString()
                        val resolved = when (cellType) {
                            "s" -> {
                                val idx = rawVal.trim().toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                            }
                            "inlineStr" -> inlineBuf.toString()
                            "str", "e", "b" -> rawVal
                            else -> {
                                val trimmed = rawVal.trim()
                                val serial = trimmed.toDoubleOrNull()
                                if (serial != null && cellStyleIdx in dateStyleIndices) {
                                    excelSerialToDateTime(serial)
                                } else {
                                    trimmed
                                }
                            }
                        }
                        while (currentRow.size < currentColIdx) {
                            currentRow.add("")
                        }
                        if (currentColIdx == currentRow.size) {
                            currentRow.add(resolved)
                        } else if (currentColIdx in currentRow.indices) {
                            currentRow[currentColIdx] = resolved
                        }
                        inCell = false
                    }
                    "row" -> if (inRow) {
                        if (currentRow.any { it.isNotBlank() } && rows.size < MAX_ROWS) {
                            rows.add(currentRow.toList())
                        }
                        inRow = false
                    }
                }
            }
        })
        return rows
    }

    internal fun excelSerialToDateTime(serial: Double): String {
        val daysOffset = if (serial >= 60.0) 25569.0 else 25568.0
        val millis = ((serial - daysOffset) * 86_400_000.0).roundToLong()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(millis))
    }

    internal fun parseColumnIndex(cellRef: String): Int? {
        if (cellRef.isEmpty()) return null
        var col = 0
        var hasLetters = false
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
                hasLetters = true
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
                hasLetters = true
            } else {
                break
            }
        }
        return if (hasLetters) col - 1 else null
    }

    private fun stripNs(qName: String): String {
        val idx = qName.indexOf(':')
        return if (idx >= 0) qName.substring(idx + 1) else qName
    }

    private fun findAttr(attributes: Attributes, name: String): String? {
        attributes.getValue(name)?.let { return it }
        val suffix = name.substringAfter(':')
        for (i in 0 until attributes.length) {
            val q = attributes.getQName(i)
            if (q == name || q.endsWith(":$suffix") || attributes.getLocalName(i) == suffix) {
                return attributes.getValue(i)
            }
        }
        return null
    }

    private fun readLeInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readLeShort(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }
}
