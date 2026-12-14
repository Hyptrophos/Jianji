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
