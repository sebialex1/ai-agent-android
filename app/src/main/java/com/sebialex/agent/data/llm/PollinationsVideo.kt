package com.sebialex.agent.data.llm

import com.sebialex.agent.data.secure.SecureSettings
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * generate_video through Pollinations' keyed service (gen.pollinations.ai, `GET /video/<prompt>`):
 * there is no keyless video endpoint today \u2014 the free anonymous tier covers images and text only, so
 * this generator always needs a Pollinations key (free to start: enter.pollinations.ai hands out
 * starter pollen; a key is saved in Settings > Models > Pollinations, the same optional one the
 * image generator uses). The chosen model runs the request; the answer is the video bytes.
 */
class PollinationsVideo(
    private val keys: com.sebialex.agent.domain.agent.KeyPool,
    /** A `publisher/model` id from gen.pollinations.ai; the video catalog's flash models are the cheap ones. */
    private val model: String,
    private val genRoot: String = "https://gen.pollinations.ai",
) : VideoGenerator {
    private val ring = SecureSettings.PROVIDER_POLLINATIONS

    override suspend fun generate(prompt: String, aspectRatio: String?, seconds: Int?, resolution: String?): GeneratedVideo =
        withContext(Dispatchers.IO) { generateInner(prompt) }

    private fun generateInner(prompt: String): GeneratedVideo {
        val key = keys.activeKey(ring)
            ?: throw IOException(
                "Pollinations video needs a Pollinations key (video generation has no free anonymous " +
                    "tier; a key is free to start at enter.pollinations.ai). Save one in " +
                    "Settings > Models > Pollinations.",
            )
        val encoded = URLEncoder.encode(prompt.trim().ifEmpty { "an interesting short video" }, "UTF-8").replace("+", "%20")
        val url = "$genRoot/video/$encoded?model=" + URLEncoder.encode(model, "UTF-8")
        var retries = 0
        while (true) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20_000
                // Rendering a clip easily takes minutes; wait longer than that before giving up.
                conn.readTimeout = 600_000
                conn.setRequestProperty("Authorization", "Bearer ${key.trim()}")
                val code = conn.responseCode
                if (code in 200..299) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val mime = conn.contentType?.substringBefore(';')?.trim().orEmpty()
                    return GeneratedVideo(bytes, mime.ifEmpty { "video/mp4" })
                }
                val text = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val detail = MediaModels.errorDetail(text)
                if (code in 500..599 && retries++ == 0) {
                    Thread.sleep(2_000)
                    continue
                }
                throw IOException(errorText(code, detail))
            } finally {
                conn.disconnect()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IOException("unreachable")
    }

    /** The failure message, naming the one thing this side of the protocol knows how to fix. */
    private fun errorText(code: Int, detail: String?): String {
        val at = if (detail.isNullOrBlank()) "" else ": $detail"
        return when {
            code == 401 || code == 402 ->
                "Pollinations rejected the video request (HTTP $code): the key is missing, spent or " +
                    "out of pollen. Check it in Settings > Models > Pollinations (free starter pollen " +
                    "at enter.pollinations.ai)."
            code == 429 ->
                "Pollinations is rate limiting video requests (HTTP 429). Wait a moment and try again."
            code == 403 ->
                "Pollinations refused this prompt (HTTP 403): its safety filter declined it.$at"
            else -> "HTTP $code$at"
        }
    }

    companion object {
        /** The default video model: a fast, cheap catalog entry (verified live against /v1/models). */
        const val DEFAULT_MODEL = "bytedance/seedance-2.5-flash"
    }
}
