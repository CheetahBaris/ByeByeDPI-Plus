package io.github.romanvht.byedpi.utility

import android.content.Context
import android.os.Build
import android.util.Log
import io.github.romanvht.byedpi.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app проверка обновлений: GitHub Releases API (`releases/latest`) + сводка
 * «что нового» из секции CHANGELOG.md по тегу. [checkWithResult] отдаёт явный
 * исход (UpToDate/Available/Failed); фоновая проверка при запуске считает
 * всё кроме Available молчанием — проверка не должна мешать запуску приложения.
 *
 * Ссылки:
 * - API: https://api.github.com/repos/<repo>/releases/latest
 * - CHANGELOG: https://raw.githubusercontent.com/<repo>/<tag>/CHANGELOG.md
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val REPO = "CheetahBaris/ByeByeDPI-Plus"
    private const val USER_AGENT = "ByeByeDPI-Plus-Updater"
    private const val TIMEOUT_MS = 10_000

    data class AppUpdate(
        val version: String,
        val changelog: String,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long,
        val releaseUrl: String,
    )

    /** Текущая версия без суффикса «-debug» (debug-сборки сравниваются как release). */
    fun currentVersion(): String = BuildConfig.VERSION_NAME.removeSuffix("-debug")

    /** Исход проверки релиза: явный для ручной проверки из настроек. */
    sealed class CheckResult {
        data object UpToDate : CheckResult()
        data class Available(val update: AppUpdate) : CheckResult()
        data class Failed(val error: String) : CheckResult()
    }

    /** Страница релизов на GitHub — запасной путь, если проверка не удалась. */
    val releasesUrl: String get() = "https://github.com/$REPO/releases"

    /** Проверяет GitHub Releases: есть ли версия новее текущей. */
    suspend fun checkWithResult(): CheckResult = withContext(Dispatchers.IO) {
        try {
            val body = httpGet("https://api.github.com/repos/$REPO/releases/latest")
                ?: return@withContext CheckResult.Failed("GitHub не ответил")
            val release = JSONObject(body)
            val tag = release.optString("tag_name").removePrefix("v").trim()
            if (tag.isBlank()) return@withContext CheckResult.Failed("У релиза нет тега")
            if (!isNewer(tag, currentVersion())) return@withContext CheckResult.UpToDate

            val asset = pickAsset(release.optJSONArray("assets"))
                ?: return@withContext CheckResult.Failed("Нет APK под архитектуру этого устройства")
            val changelog = fetchChangelog(tag)
                ?: release.optString("body").ifBlank { null }
                ?: ""
            CheckResult.Available(
                AppUpdate(
                    version = tag,
                    changelog = changelog,
                    apkUrl = asset.url,
                    apkName = asset.name,
                    apkSize = asset.size,
                    releaseUrl = release.optString("html_url"),
                )
            )
        } catch (exception: Exception) {
            Log.w(TAG, "Update check failed", exception)
            CheckResult.Failed(exception.message ?: "Ошибка сети")
        }
    }

    /** Секция «что нового» для произвольной версии (диалог после обновления). */
    suspend fun changelogForVersion(version: String): String? = withContext(Dispatchers.IO) {
        try {
            val markdown = httpGet("https://raw.githubusercontent.com/$REPO/v$version/CHANGELOG.md")
                ?: return@withContext null
            extractSection(markdown, version)
        } catch (exception: Exception) {
            Log.w(TAG, "Changelog fetch failed for v$version", exception)
            null
        }
    }

    /** Скачивает APK в cacheDir/apk/, отдаёт прогресс в процентах (0..100). */
    suspend fun download(
        context: Context,
        update: AppUpdate,
        onProgress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "apk").apply { mkdirs() }
        val file = File(dir, update.apkName)
        if (file.exists()) file.delete()

        val connection = (URL(update.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = 30_000
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) onProgress((downloaded * 100 / total).toInt())
                    }
                }
            }
            file
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Удаляет скачанные APK из cacheDir/apk/. Вызывается при запуске (остаток
     * прошлой сессии, если установка не состоялась) и при ошибке загрузки
     * (недокачанный файл) — APK не должен занимать память без дела.
     */
    fun cleanDownloadedApks(context: Context) {
        runCatching {
            File(context.cacheDir, "apk").listFiles()?.forEach { it.delete() }
        }
    }

    // ---- internals ----

    private data class Asset(val name: String, val url: String, val size: Long)

    /** APK под ABI устройства; fallback — universal. */
    private fun pickAsset(assets: org.json.JSONArray?): Asset? {
        if (assets == null) return null
        val entries = mutableListOf<Asset>()
        for (i in 0 until assets.length()) {
            val obj = assets.optJSONObject(i) ?: continue
            entries += Asset(
                name = obj.optString("name"),
                url = obj.optString("browser_download_url"),
                size = obj.optLong("size"),
            )
        }
        val supported = Build.SUPPORTED_ABIS.toList()
        return entries.firstOrNull { asset -> supported.any { asset.name.contains(it) } }
            ?: entries.firstOrNull { it.name.contains("universal") }
    }

    private fun fetchChangelog(tag: String): String? {
        val markdown = httpGet("https://raw.githubusercontent.com/$REPO/$tag/CHANGELOG.md")
            ?: return null
        return extractSection(markdown, tag.removePrefix("v"))
    }

    /** Секция «## [version]» до следующего «## » заголовка; markdown снят под plain-диалог. */
    internal fun extractSection(markdown: String, version: String): String? {
        val lines = markdown.lines()
        val start = lines.indexOfFirst { it.startsWith("## [$version]") }
        if (start < 0) return null
        val rest = lines.drop(start + 1)
        val end = rest.indexOfFirst { it.startsWith("## ") }
        val section = if (end < 0) rest else rest.take(end)
        return cleanMarkdown(section).trim().ifBlank { null }
    }

    /** Минимальное снятие markdown для TextView без разметки: жирный, backticks, заголовки, маркеры. */
    private fun cleanMarkdown(lines: List<String>): String = lines.joinToString("\n") { line ->
        line.replace(Regex("^\\s*#{1,6}\\s*"), "")
            .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            .replace("`", "")
            .replace(Regex("^(\\s*)-\\s+"), "$1• ")
    }

    /** Покомпонентное сравнение «X.Y.Z»: true, если candidate новее current. */
    internal fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.').mapNotNull { it.trim().toIntOrNull() }
        val b = current.split('.').mapNotNull { it.trim().toIntOrNull() }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun httpGet(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
            if (url.contains("api.github.com")) {
                setRequestProperty("Accept", "application/vnd.github+json")
            }
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "HTTP ${connection.responseCode} for $url")
                null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } finally {
            connection.disconnect()
        }
    }
}