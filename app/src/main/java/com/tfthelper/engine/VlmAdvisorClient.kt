package com.tfthelper.engine

import android.graphics.Bitmap
import android.util.Base64
import com.google.gson.Gson
import com.tfthelper.data.models.TftMetaDatabase
import com.tfthelper.data.models.VlmAdviceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Optional Vision-LLM advisor client compatible with any OpenAI-format Vision API
 * (Gemini OpenAI endpoint, Qwen-VL, DeepSeek/OpenAI, etc.).
 * Compresses the screenshot to <= 960px wide JPEG to keep latency ~1.5-2.5s and token cost minimal.
 */
class VlmAdvisorClient {

    private val gson = Gson()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    data class VlmConfig(
        val baseUrl: String,
        val apiKey: String,
        val model: String
    ) {
        val isConfigured: Boolean
            get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
    }

    suspend fun requestDeepAdvice(
        screenshot: Bitmap,
        state: MatchStateTracker.Snapshot,
        meta: TftMetaDatabase,
        config: VlmConfig
    ): Result<VlmAdviceResponse> = withContext(Dispatchers.IO) {
        if (!config.isConfigured) {
            return@withContext Result.failure(IllegalStateException("未配置多模态大模型 API Key，请先在主界面设置"))
        }
        try {
            val base64Jpeg = encodeResizedJpeg(screenshot, maxWidth = 960, quality = 75)
            val compSummary = meta.comps.take(8).joinToString("; ") { c ->
                "${c.nameZh}[${c.playstyle}|核心:${c.coreUnits.take(3).joinToString("/") { it.nameZh }}]"
            }

            val systemPrompt = """
                你是云顶之弈(TFT Patch ${meta.patch})顶尖王者教练。
                根据玩家提供的平板游戏实时截图与当前对局状态，只返回严格 JSON（不要加 markdown 代码块或多余解释），字段如下：
                {
                  "recommended_item": "最多18字，推荐立刻合成或预留的装备",
                  "target_comp": "最多16字，当前最适合锁定的转型阵容",
                  "next_move": "最多12字，本回合行动指令（如拉8大搜/吃50利息）",
                  "reason": "最多45字，一句话核心理由"
                }
            """.trimIndent()

            val userText = """
                当前状态：阶段=${state.stage}，血量=${state.hp}，金币=${state.gold}，人口=${state.level}，连胜连败=${state.streak.labelZh}，
                已记录散件=${state.ownedComponents.joinToString(",")}，已穿戴成装=${state.equippedItems.joinToString(",")}。
                当前版本主流阵容参考：$compSummary
            """.trimIndent()

            val payload = JSONObject().apply {
                put("model", config.model.trim())
                put("temperature", 0.2)
                put("max_tokens", 260)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", JSONArray().apply {
                            put(JSONObject().apply {
                                put("type", "text")
                                put("text", userText)
                            })
                            put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().apply {
                                    put("url", "data:image/jpeg;base64,$base64Jpeg")
                                })
                            })
                        })
                    })
                })
            }

            val endpoint = config.baseUrl.trim().trimEnd('/') + "/chat/completions"
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${config.apiKey.trim()}")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(RuntimeException("API 请求失败 (HTTP ${response.code})"))
                }
                val parsed = parseOpenAiJsonResponse(rawBody)
                    ?: return@withContext Result.failure(RuntimeException("大模型返回格式异常，无法解析 JSON"))
                Result.success(parsed)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun encodeResizedJpeg(bitmap: Bitmap, maxWidth: Int, quality: Int): String {
        val scaled = if (bitmap.width > maxWidth) {
            val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
            val targetHeight = (bitmap.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxWidth, targetHeight, true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    companion object {
        fun parseOpenAiJsonResponse(rawApiBody: String): VlmAdviceResponse? {
            return runCatching {
                val root = JSONObject(rawApiBody)
                val content = root.getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                extractAdviceJson(content)
            }.getOrNull()
        }

        fun extractAdviceJson(rawContent: String): VlmAdviceResponse? {
            val cleaned = rawContent
                .replace(Regex("```json\\s*", RegexOption.IGNORE_CASE), "")
                .replace("```", "")
                .trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val jsonSlice = cleaned.substring(start, end + 1)
            return runCatching {
                Gson().fromJson(jsonSlice, VlmAdviceResponse::class.java)
            }.getOrNull()
        }
    }
}
