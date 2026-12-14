package com.jianji.ledger.capture.parser

import kotlin.math.abs

data class OcrLineBox(
    val text: String,
    val top: Int,
    val left: Int,
    val height: Int
)

object WeChatOcrPolicy {

    private val blockedWindowShortNames = setOf(
        "ChattingUI",
        "LauncherUI",
        "SnsTimeLineUI",
        "WalletBalanceDetailUI",
        "BillUI",
        "k2"
    )

    private val candidateWindowShortNames = setOf(
        "UIPageFragmentActivity",
        "WalletOrderInfoNewUI",
        "WalletPaidOrderUI",
        "WalletPayUI",
        "WalletPayResultUI",
        "RemittanceResultUI",
        "RemittanceDetailUI",
        "RemittanceUI",
        "LuckyMoneyDetailUI",
        "LuckyMoneyNotHookReceiveUI",
        "WalletOfflineCoinPurseUI"
    )

    fun isOcrCandidateWindow(windowClass: String): Boolean {
        val trimmed = windowClass.trim()
        if (trimmed.isEmpty()) return false
        val shortName = trimmed.substringAfterLast('.')
        if (blockedWindowShortNames.any { shortName.equals(it, ignoreCase = true) || trimmed.contains(it, ignoreCase = true) }) {
            return false
        }
        return candidateWindowShortNames.any { shortName.equals(it, ignoreCase = true) }
    }

    private val discountNoiseMarkers = listOf(
        "立减", "满减", "优惠", "券", "抵扣", "返现", "原价",
        "Discount", "Coupon", "Original"
    )

    private val clockLineRegex = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*[)）]*)?$")
    private val splitNumberRegex = Regex("^[+-]?[\\d,]+(?:\\.\\d{1,2})?$")

    fun pickHeroAmountCents(boxes: List<OcrLineBox>, imageHeight: Int): Long? {
        val clean = boxes.mapNotNull { box ->
            val t = box.text.trim()
            if (t.isEmpty()) null else box.copy(text = t)
        }
        if (clean.isEmpty()) return null

        val sortedByTop = clean.sortedWith(compareBy<OcrLineBox> { it.top }.thenBy { it.left })
        val mergedBoxes = ArrayList<OcrLineBox>(sortedByTop.size)
        val currentRow = ArrayList<OcrLineBox>(4)
        var rowAnchorTop = sortedByTop.first().top
        var rowMinHeight = sortedByTop.first().height.coerceAtLeast(0)

        fun flushRow(row: List<OcrLineBox>) {
            val ordered = row.sortedBy { it.left }
            var i = 0
            while (i < ordered.size) {
                val cur = ordered[i]
                val next = ordered.getOrNull(i + 1)
                if ((cur.text == "¥" || cur.text == "￥") && next != null && splitNumberRegex.matches(next.text)) {
                    mergedBoxes.add(
                        OcrLineBox(
                            text = "¥${next.text}",
                            top = minOf(cur.top, next.top),
                            left = cur.left,
                            height = maxOf(cur.height, next.height)
                        )
                    )
                    i += 2
                } else {
                    mergedBoxes.add(cur)
                    i++
                }
            }
        }

        for (box in sortedByTop) {
            if (currentRow.isEmpty()) {
                currentRow.add(box)
                rowAnchorTop = box.top
                rowMinHeight = box.height.coerceAtLeast(0)
                continue
            }
            val candidateMinHeight = minOf(rowMinHeight, box.height.coerceAtLeast(0))
            val tolerance = maxOf(16, candidateMinHeight / 2)
            if (abs(box.top - rowAnchorTop) <= tolerance) {
                currentRow.add(box)
                rowMinHeight = candidateMinHeight
            } else {
                flushRow(currentRow)
                currentRow.clear()
                currentRow.add(box)
                rowAnchorTop = box.top
                rowMinHeight = box.height.coerceAtLeast(0)
            }
        }
        if (currentRow.isNotEmpty()) {
            flushRow(currentRow)
        }

        var bestCents: Long? = null
        var bestScore = Int.MIN_VALUE
        for (box in mergedBoxes) {
            val txt = box.text
            if (clockLineRegex.matches(txt)) continue
            if (discountNoiseMarkers.any { txt.contains(it, ignoreCase = true) }) continue

            val standaloneCents = AmountExtractor.extractExactStandaloneAmountCents(txt)
            val candidateCents = standaloneCents ?: AmountExtractor.extractAmountCents(txt) ?: continue
            var score = box.height.coerceAtLeast(0) * 10
            if (txt.contains('¥') || txt.contains('￥')) score += 120
            if (imageHeight > 0 && box.top in (imageHeight * 0.10f).toInt()..(imageHeight * 0.65f).toInt()) {
                score += 80
            }
            if (Regex("\\.\\d{2}\\b").containsMatchIn(txt)) score += 40
            if (standaloneCents == null) score -= 60

            if (score > bestScore) {
                bestScore = score
                bestCents = candidateCents
            }
        }
        return bestCents
    }

    fun sortOcrLinesInReadingOrder(boxes: List<OcrLineBox>): List<String> {
        val clean = boxes.mapNotNull { box ->
            val t = box.text.trim()
            if (t.isEmpty()) null else box.copy(text = t)
        }
        if (clean.isEmpty()) return emptyList()

        val sortedByTop = clean.sortedWith(compareBy<OcrLineBox> { it.top }.thenBy { it.left })
        val result = ArrayList<String>(sortedByTop.size)
        val currentRow = ArrayList<OcrLineBox>(4)
        var rowAnchorTop = sortedByTop.first().top
        var rowMinHeight = sortedByTop.first().height.coerceAtLeast(0)

        for (box in sortedByTop) {
            if (currentRow.isEmpty()) {
                currentRow.add(box)
                rowAnchorTop = box.top
                rowMinHeight = box.height.coerceAtLeast(0)
                continue
            }
            val candidateMinHeight = minOf(rowMinHeight, box.height.coerceAtLeast(0))
            val tolerance = maxOf(16, candidateMinHeight / 2)
            if (abs(box.top - rowAnchorTop) <= tolerance) {
                currentRow.add(box)
                rowMinHeight = candidateMinHeight
            } else {
                currentRow.sortedBy { it.left }.forEach { result.add(it.text) }
                currentRow.clear()
                currentRow.add(box)
                rowAnchorTop = box.top
                rowMinHeight = box.height.coerceAtLeast(0)
            }
        }
        if (currentRow.isNotEmpty()) {
            currentRow.sortedBy { it.left }.forEach { result.add(it.text) }
        }
        return result
    }
}
