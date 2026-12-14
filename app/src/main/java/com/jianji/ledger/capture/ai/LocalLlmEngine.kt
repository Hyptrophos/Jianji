package com.jianji.ledger.capture.ai

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.jianji.ledger.data.AppPreferences
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 100% offline on-device small LLM engine backed by MediaPipe tasks-genai (.task model bundles).
 * Lazily loads the user-imported local model on demand, enforces an 8s per-call timeout,
 * and automatically unloads native memory after 45s of inactivity.
 */
object LocalLlmEngine {

    const val RECOMMENDED_MODEL_FILE = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
    const val RECOMMENDED_MODEL_URL =
        "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
    const val RECOMMENDED_MODEL_MIRROR_URL =
        "https://hf-mirror.com/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"

    private const val MIN_MODEL_BYTES = 10L * 1024L * 1024L
    private const val MAX_MODEL_BYTES = 2_500L * 1024L * 1024L
    private const val IDLE_RELEASE_MS = 45_000L
    private const val INFERENCE_TIMEOUT_MS = 8_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineLock = Any()
    private val inFlight = AtomicBoolean(false)
    private val releaseRequested = AtomicBoolean(false)

    @Volatile
    private var llmInference: LlmInference? = null

    private val idleReleaseRunnable = Runnable {
        synchronized(engineLock) {
            if (inFlight.get()) {
                scheduleIdleReleaseLocked()
            } else {
                closeInferenceLocked()
            }
        }
    }

    fun modelFile(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "ai_models")
        return File(dir, "local_bill_model.task")
    }

    fun hasInstalledModel(context: Context): Boolean {
        val f = modelFile(context)
        return f.exists() && f.isFile && f.length() >= MIN_MODEL_BYTES
    }

    fun isReady(context: Context): Boolean {
        val appCtx = context.applicationContext
        return AppPreferences(appCtx).localAiEnabled && hasInstalledModel(appCtx)
    }

    fun isBusy(): Boolean = inFlight.get()

    fun importModelFromUri(context: Context, uri: Uri, displayName: String): Long {
        val appCtx = context.applicationContext
        val lowerName = displayName.lowercase()
        if (lowerName.endsWith(".gguf")) {
            throw IllegalArgumentException(
                "当前端侧推理引擎支持 .task / .bin 格式的 LiteRT 模型包，暂不直接支持 .gguf。推荐导入 Qwen2.5-0.5B-Instruct (.task)。"
            )
        }
        val destFile = modelFile(appCtx)
        val dir = destFile.parentFile ?: throw IllegalStateException("模型目录创建失败")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("无法创建模型目录")
        }
        val tempFile = File(dir, "local_bill_model.task.tmp")
        var total = 0L
        try {
            val input = appCtx.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法读取所选模型文件")
            input.use { stream ->
                FileOutputStream(tempFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_MODEL_BYTES) {
                            throw IllegalArgumentException("模型文件超过 2.5 GB 限制")
                        }
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            }
            if (total < MIN_MODEL_BYTES) {
                throw IllegalArgumentException("文件过小，不像有效的离线大模型包（至少需要 10 MB）")
            }

            releaseNow()
            if (destFile.exists() && !destFile.delete()) {
                throw IllegalStateException("旧模型文件替换失败")
            }
            if (!tempFile.renameTo(destFile)) {
                throw IllegalStateException("模型文件落盘失败")
            }

            val prefs = AppPreferences(appCtx)
            prefs.localAiModelName = displayName.ifBlank { RECOMMENDED_MODEL_FILE }
            prefs.localAiModelSizeBytes = total
            prefs.localAiEnabled = true
            return total
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }
    }

    fun removeInstalledModel(context: Context) {
        val appCtx = context.applicationContext
        releaseNow()
        val f = modelFile(appCtx)
        if (f.exists()) {
            runCatching { f.delete() }
        }
        val prefs = AppPreferences(appCtx)
        prefs.localAiEnabled = false
        prefs.localAiModelName = ""
        prefs.localAiModelSizeBytes = 0L
    }

    /**
     * Runs blocking inference on the calling worker thread. Never call on the main thread.
     * Returns Pair(responseText, errorReason).
     */
    fun inferRawBlocking(context: Context, prompt: String): Pair<String?, String?> {
        val appCtx = context.applicationContext
        if (!isReady(appCtx)) return null to "not_ready"

        val acquired = synchronized(engineLock) {
            if (inFlight.compareAndSet(false, true)) {
                releaseRequested.set(false)
                cancelIdleReleaseLocked()
                true
            } else {
                false
            }
        }
        if (!acquired) return null to "busy"

        return try {
            val engine = getOrCreateInferenceIfActive(appCtx)
                ?: return null to "released"
            val sessionOpts = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTemperature(0.05f)
                .setTopK(1)
                .setTopP(0.9f)
                .build()
            LlmInferenceSession.createFromOptions(engine, sessionOpts).use { session ->
                session.addQueryChunk(prompt)
                val future = session.generateResponseAsync()
                try {
                    val reply = future.get(INFERENCE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    reply to null
                } catch (_: TimeoutException) {
                    runCatching { session.cancelGenerateResponseAsync() }
                    runCatching { future.cancel(true) }
                    null to "timeout"
                }
            }
        } catch (t: Throwable) {
            null to (t.message ?: t.javaClass.simpleName)
        } finally {
            finishRequest()
        }
    }

    fun releaseNow() {
        synchronized(engineLock) {
            cancelIdleReleaseLocked()
            if (inFlight.get()) {
                releaseRequested.set(true)
            } else {
                releaseRequested.set(false)
                closeInferenceLocked()
            }
        }
    }

    private fun getOrCreateInferenceIfActive(appCtx: Context): LlmInference? {
        synchronized(engineLock) {
            if (releaseRequested.get()) return null
            llmInference?.let { return it }
            val file = modelFile(appCtx)
            if (!file.exists()) return null
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(file.absolutePath)
                .setMaxTokens(512)
                .setMaxTopK(16)
                .setPreferredBackend(LlmInference.Backend.CPU)
                .build()
            return LlmInference.createFromOptions(appCtx, options).also {
                llmInference = it
            }
        }
    }

    private fun finishRequest() {
        synchronized(engineLock) {
            inFlight.set(false)
            val shouldClose = releaseRequested.getAndSet(false)
            if (shouldClose) {
                cancelIdleReleaseLocked()
                closeInferenceLocked()
            } else {
                scheduleIdleReleaseLocked()
            }
        }
    }

    private fun cancelIdleReleaseLocked() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
    }

    private fun scheduleIdleReleaseLocked() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        mainHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS)
    }

    private fun closeInferenceLocked() {
        val cur = llmInference
        llmInference = null
        if (cur != null) {
            runCatching { cur.close() }
        }
    }
}
