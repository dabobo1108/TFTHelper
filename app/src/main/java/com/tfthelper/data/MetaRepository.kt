package com.tfthelper.data

import android.content.Context
import com.google.gson.Gson
import com.tfthelper.data.models.TftMetaDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Loads bundled default meta JSON, caches hot-updated meta JSON locally,
 * and enforces strict integrity gates so corrupted/empty patch-day pulls
 * can never overwrite a working local database.
 */
class MetaRepository(private val context: Context) {

    private val gson = Gson()
    private val cacheFile = File(context.filesDir, "tft_meta_cached.json")
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var currentMeta: TftMetaDatabase = loadInitialMeta()
        private set

    private fun loadInitialMeta(): TftMetaDatabase {
        if (cacheFile.exists()) {
            runCatching {
                val parsed = gson.fromJson(cacheFile.readText(), TftMetaDatabase::class.java)
                if (validateMeta(parsed).isValid) {
                    return parsed
                }
            }
        }
        return loadBundledDefault()
    }

    fun loadBundledDefault(): TftMetaDatabase {
        val raw = context.assets.open("tft_meta_default.json").bufferedReader().use { it.readText() }
        return gson.fromJson(raw, TftMetaDatabase::class.java)
    }

    suspend fun syncFromUrl(url: String): SyncResult = withContext(Dispatchers.IO) {
        if (url.isBlank() || (!url.startsWith("https://") && !url.startsWith("http://"))) {
            return@withContext SyncResult(false, "更新地址无效，请填写以 https:// 开头的 JSON 链接")
        }
        try {
            val request = Request.Builder()
                .url(url.trim())
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext SyncResult(false, "拉取失败：HTTP ${response.code}")
                }
                val body = response.body?.string().orEmpty()
                val parsed = gson.fromJson(body, TftMetaDatabase::class.java)
                val check = validateMeta(parsed)
                if (!check.isValid) {
                    return@withContext SyncResult(false, "数据完整性校验未通过，已保留旧版本：${check.reason}")
                }
                cacheFile.writeText(body)
                currentMeta = parsed
                SyncResult(true, "已热更新至 Patch ${parsed.patch}（${parsed.comps.size}套阵容，${parsed.augments.size}个海克斯）")
            }
        } catch (e: Exception) {
            SyncResult(false, "网络异常，已保留本地缓存：${e.localizedMessage ?: "未知错误"}")
        }
    }

    companion object {
        fun validateMeta(meta: TftMetaDatabase?): ValidationResult {
            if (meta == null) return ValidationResult(false, "JSON 解析为空")
            if (meta.patch.isBlank()) return ValidationResult(false, "缺少版本号 patch")
            if (meta.components.size < 8) return ValidationResult(false, "散件数量不足 (${meta.components.size} < 8)")
            if (meta.completedItems.size < 25) return ValidationResult(false, "成装数量不足 (${meta.completedItems.size} < 25)")
            if (meta.augments.size < 10) return ValidationResult(false, "海克斯数量不足 (${meta.augments.size} < 10)")
            if (meta.comps.size < 5) return ValidationResult(false, "阵容数量不足 (${meta.comps.size} < 5)")
            return ValidationResult(true, "OK")
        }
    }
}

data class ValidationResult(val isValid: Boolean, val reason: String)
data class SyncResult(val success: Boolean, val message: String)
