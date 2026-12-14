package com.jianji.ledger.capture

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.jianji.ledger.capture.parser.OcrLineBox
import com.jianji.ledger.capture.parser.WeChatOcrPolicy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline Chinese OCR helper used exclusively as a last-resort fallback on WeChat
 * payment-result windows when accessibility nodes are stripped.
 * Always releases HardwareBuffer/Bitmaps immediately and closes the native model
 * after 30 seconds of inactivity.
 */
object WeChatOcrEngine {

    private const val MAX_OCR_WIDTH_PX = 720
    private const val IDLE_RELEASE_MS = 30_000L

    private val inFlight = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizerLock = Any()

    @Volatile
    private var recognizer: TextRecognizer? = null

    private val idleReleaseRunnable = Runnable {
        if (inFlight.get()) {
            scheduleIdleRelease()
        } else {
            closeRecognizer()
        }
    }

    fun isBusy(): Boolean = inFlight.get()

    @RequiresApi(Build.VERSION_CODES.R)
    fun recognizeHardwareBuffer(
        hardwareBuffer: HardwareBuffer,
        colorSpace: ColorSpace?,
        onResult: (lines: List<String>, error: String?) -> Unit
    ) {
        if (!inFlight.compareAndSet(false, true)) {
            runCatching { hardwareBuffer.close() }
            onResult(emptyList(), "busy")
            return
        }

        var bitmapForOcr: Bitmap? = null
        try {
            val hwBitmap = try {
                Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
            } finally {
                runCatching { hardwareBuffer.close() }
            }

            if (hwBitmap == null) {
                inFlight.set(false)
                onResult(emptyList(), "wrap_null")
                return
            }

            val swBitmap = try {
                hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                runCatching { hwBitmap.recycle() }
            }

            if (swBitmap == null) {
                inFlight.set(false)
                onResult(emptyList(), "copy_null")
                return
            }

            val croppedBitmap = try {
                if (swBitmap.height > 200) {
                    val cropTop = (swBitmap.height * 0.045f).toInt().coerceIn(0, swBitmap.height - 100)
                    val cropped = Bitmap.createBitmap(swBitmap, 0, cropTop, swBitmap.width, swBitmap.height - cropTop)
                    if (cropped !== swBitmap) {
                        runCatching { swBitmap.recycle() }
                    }
                    cropped
                } else {
                    swBitmap
                }
            } catch (t: Throwable) {
                runCatching { swBitmap.recycle() }
                throw t
            }

            bitmapForOcr = if (croppedBitmap.width > MAX_OCR_WIDTH_PX) {
                val targetHeight = ((croppedBitmap.height.toLong() * MAX_OCR_WIDTH_PX) / croppedBitmap.width)
                    .toInt()
                    .coerceAtLeast(1)
                val resized = Bitmap.createScaledBitmap(croppedBitmap, MAX_OCR_WIDTH_PX, targetHeight, true)
                if (resized !== croppedBitmap) {
                    runCatching { croppedBitmap.recycle() }
                }
                resized
            } else {
                croppedBitmap
            }
        } catch (t: Throwable) {
            bitmapForOcr?.let { runCatching { it.recycle() } }
            inFlight.set(false)
            onResult(emptyList(), t.message ?: t.javaClass.simpleName)
            return
        }

        val readyBitmap = bitmapForOcr

        cancelIdleRelease()
        val client = getOrCreateRecognizer()
        try {
            val image = InputImage.fromBitmap(readyBitmap, 0)
            client.process(image).addOnCompleteListener { task ->
                try {
                    if (task.isSuccessful) {
                        val visionText = task.result
                        val boxes = ArrayList<OcrLineBox>(32)
                        if (visionText != null) {
                            for (block in visionText.textBlocks) {
                                for (line in block.lines) {
                                    val box = line.boundingBox
                                    boxes.add(
                                        OcrLineBox(
                                            text = line.text,
                                            top = box?.top ?: 0,
                                            left = box?.left ?: 0,
                                            height = box?.height() ?: 0
                                        )
                                    )
                                }
                            }
                        }
                        val ordered = WeChatOcrPolicy.sortOcrLinesInReadingOrder(boxes)
                        onResult(ordered, null)
                    } else {
                        val err = task.exception?.message ?: task.exception?.javaClass?.simpleName ?: "ocr_failed"
                        onResult(emptyList(), err)
                    }
                } finally {
                    runCatching { readyBitmap.recycle() }
                    inFlight.set(false)
                    scheduleIdleRelease()
                }
            }
        } catch (t: Throwable) {
            runCatching { readyBitmap.recycle() }
            inFlight.set(false)
            scheduleIdleRelease()
            onResult(emptyList(), t.message ?: t.javaClass.simpleName)
        }
    }

    fun releaseNow() {
        cancelIdleRelease()
        closeRecognizer()
    }

    private fun getOrCreateRecognizer(): TextRecognizer {
        return recognizer ?: synchronized(recognizerLock) {
            recognizer ?: TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            ).also { recognizer = it }
        }
    }

    private fun cancelIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
    }

    private fun scheduleIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        mainHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS)
    }

    private fun closeRecognizer() {
        val toClose = synchronized(recognizerLock) {
            val cur = recognizer
            recognizer = null
            cur
        }
        if (toClose != null) {
            runCatching { toClose.close() }
        }
    }
}
