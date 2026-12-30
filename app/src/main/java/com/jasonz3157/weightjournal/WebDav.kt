package com.jasonz3157.weightjournal

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val SYNC_FILE = "weight-journal.json"
private const val MAX_SYNC_ATTEMPTS = 4
private val strongEtag = Regex("\"[\\x21\\x23-\\x7E]*\"")
private val nutstoreBareEtag = Regex("[A-Za-z0-9_+.:=/\\-]+")
private val json = "application/json".toMediaType()
private val xml = "application/xml".toMediaType()
private val lockBody = """
    <?xml version="1.0" encoding="utf-8"?>
    <lockinfo xmlns="DAV:">
        <lockscope><exclusive /></lockscope>
        <locktype><write /></locktype>
    </lockinfo>
""".trimIndent().toRequestBody(xml)
private val etagProperty = """<propfind xmlns="DAV:"><prop><getetag/></prop></propfind>""".toRequestBody(xml)
private const val MAX_SNAPSHOT_BYTES = 16L * 1024 * 1024

internal data class DavSettings(val address: HttpUrl, val username: String, val password: String) {
    val isNutstore get() = address.host == "dav.jianguoyun.com" && address.port == 443
    val fileUrl: HttpUrl
        get() {
            if (address.encodedPath.endsWith(".json", ignoreCase = true)) return address
            val path = address.encodedPath.trimEnd('/')
            return address.newBuilder().encodedPath("$path/$SYNC_FILE").build()
        }

    companion object {
        fun validate(address: String, username: String, password: String): DavSettings {
            val input = address.trim()
            val url = input.toHttpUrlOrNull()
            require(url != null && url.isHttps && url.encodedUsername.isEmpty() &&
                url.encodedPassword.isEmpty() && url.encodedQuery == null && url.encodedFragment == null &&
                '@' !in input.substringAfter("://").substringBefore('/')) {
                "请输入 HTTPS WebDAV 地址，用户名和密码请单独填写。"
            }
            require(username.isNotBlank() && username.none { it == ':' || it == '\n' || it == '\r' }) {
                "请输入有效的 WebDAV 用户名。"
            }
            require(password.isNotEmpty()) { "请输入 WebDAV 密码。" }
            return DavSettings(url, username, password)
        }
    }
}

internal class DavException(message: String, cause: Throwable? = null) : IOException(message, cause)

private data class FileLock(val token: String, val created: Boolean)
private data class DavSnapshot(val journal: Journal?, val exists: Boolean, val etag: String?)
private class FileLocked(request: Request) : IOException() {
    val method = request.method
    val rejectedVersion = if (method == "PUT") {
        request.header("If-Match") ?: request.header("If-None-Match")
    } else null
}

internal class WebDavClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    fun exchange(settings: DavSettings, local: () -> Journal): Journal {
        val request = Request.Builder().url(settings.fileUrl)
            .header("Cache-Control", "no-cache, no-store")
            .header("Authorization", Credentials.basic(settings.username, settings.password, Charsets.UTF_8))
            .build()
        var rejectedVersion: String? = null
        repeat(MAX_SYNC_ATTEMPTS) { attempt ->
            try {
                exchangeOnce(request, local, settings.isNutstore, rejectedVersion)?.let { return it }
                rejectedVersion = null
            } catch (locked: FileLocked) {
                if (!settings.isNutstore) throw DavException("WebDAV 同步文件已锁定，请稍后重试。")
                if (attempt == MAX_SYNC_ATTEMPTS - 1) {
                    throw DavException("坚果云同步文件仍被锁定（${locked.method} 423）。本地记录已保留，请暂停其他设备的同步，稍后再试。")
                }
                if (locked.rejectedVersion != null) rejectedVersion = locked.rejectedVersion
                pause(500L shl attempt)
            }
        }
        throw DavException("同步文件正在被其他设备更新，请稍后重试。")
    }

    // 返回 null 表示版本已改变，下一轮必须重新读取并合并两端的记录。
    private fun exchangeOnce(
        request: Request,
        local: () -> Journal,
        nutstore: Boolean,
        rejectedVersion: String?,
    ): Journal? {
        var snapshot = getSnapshot(request, nutstore)
        var remote = snapshot.journal ?: Journal()
        var merged = remote.merge(local())
        if (snapshot.journal != null && merged === remote) return remote

        // 坚果云的 GET 可能不带 ETag。先查询版本，避免先加锁再尝试不带锁令牌的写入。
        if (nutstore && snapshot.exists && snapshot.etag == null) {
            val etag = discoverEtag(request)
            if (etag != null) {
                snapshot = getSnapshotWithDiscoveredEtag(request, etag) ?: return null
                remote = snapshot.journal ?: Journal()
                merged = remote.merge(local())
                if (snapshot.journal != null && merged === remote) return remote
            }
        }

        val version = if (snapshot.exists) snapshot.etag else "*"
        // 仅在无法校验版本，或同一版本的条件写入被拒绝时申请独占锁。
        if (nutstore && (version == null || version == rejectedVersion)) {
            val lock = acquireLock(request)
            if (lock != null) return exchangeWithLock(request, local, lock)
            if (version == null) throw DavException("坚果云未提供可用于安全写入的文件锁或 ETag。本地记录已保留。")
        }
        val condition = if (snapshot.exists) "If-Match" else "If-None-Match"
        val put = request.newBuilder()
            .header(condition, version ?: throw DavException("WebDAV 服务器需提供强 ETag 才能安全写入。"))
            .put(merged.toJson().toRequestBody(json)).build()
        http.newCall(put).execute().use { response ->
            if (response.isSuccessful) return merged
            if (response.code == 412) return null
            throw responseError(response)
        }
    }

    private fun getSnapshot(request: Request, nutstore: Boolean): DavSnapshot =
        http.newCall(request).execute().use { response -> response.versionedSnapshot(nutstore) }

    private fun Response.versionedSnapshot(nutstore: Boolean): DavSnapshot =
        DavSnapshot(
            journal = readSnapshot(this, allowEmpty = nutstore),
            exists = code != 404,
            etag = if (code == 404) null else usableEtag(header("ETag"), nutstore),
        )

    private fun getSnapshotWithDiscoveredEtag(request: Request, etag: String): DavSnapshot? {
        val conditionalRead = request.newBuilder().header("If-Match", etag).build()
        val snapshot = http.newCall(conditionalRead).execute().use { response ->
            if (response.code == 404 || response.code == 412) null else response.versionedSnapshot(nutstore = true)
        } ?: return null
        val currentEtag = snapshot.etag ?: discoverEtag(request)
        return snapshot.copy(etag = etag).takeIf { currentEtag == etag }
    }

    private fun discoverEtag(request: Request): String? {
        val head = request.newBuilder().head().build()
        http.newCall(head).execute().use { response ->
            if (response.isSuccessful) usableEtag(response.header("ETag"), nutstore = true)?.let { return it }
            else if (response.code !in setOf(403, 404, 405, 501)) throw responseError(response)
        }
        val propfind = request.newBuilder().header("Depth", "0").method("PROPFIND", etagProperty).build()
        return http.newCall(propfind).execute().use { response ->
            if (!response.isSuccessful && response.code !in setOf(403, 404, 405, 501)) throw responseError(response)
            if (response.code == 207) usableEtag(response.readDavPropertyEtag(), nutstore = true) else null
        }
    }

    private fun usableEtag(value: String?, nutstore: Boolean): String? {
        val tag = value?.trim() ?: return null
        return tag.takeIf {
            strongEtag.matches(it) ||
                (nutstore && !it.startsWith("W/", ignoreCase = true) && nutstoreBareEtag.matches(it))
        }
    }

    private fun exchangeWithLock(request: Request, local: () -> Journal, lock: FileLock): Journal? {
        try {
            val guarded = request.newBuilder().header("If", "(${lock.token})").build()
            val snapshot = if (lock.created) null else http.newCall(guarded).execute().use { response ->
                if (response.code == 404 || response.code == 412) return null
                readSnapshot(response, allowEmpty = true)
            }
            val remote = snapshot ?: Journal()
            val merged = remote.merge(local())
            if (snapshot != null && merged === remote) return remote

            val put = guarded.newBuilder().put(merged.toJson().toRequestBody(json)).build()
            http.newCall(put).execute().use { response ->
                if (response.isSuccessful) return merged
                if (response.code == 412) return null
                throw responseError(response)
            }
        } finally {
            releaseLock(request, lock.token)
        }
    }

    private fun acquireLock(request: Request): FileLock? {
        val lockRequest = request.newBuilder()
            .header("Depth", "0")
            .header("Timeout", "Second-60")
            .method("LOCK", lockBody)
            .build()
        return http.newCall(lockRequest).execute().use { response ->
            if (response.code == 405 || response.code == 501) return null
            if (response.code != 200 && response.code != 201) throw responseError(response)
            // LOCK 已成功，未拿到令牌时不能假定没有锁并继续 PUT。
            val token = response.readDavLockToken()
                ?: throw DavException("坚果云已加锁但未返回有效的锁令牌。本地记录已保留，请等待锁过期后重试。")
            FileLock(token, response.code == 201)
        }
    }

    private fun releaseLock(request: Request, token: String) {
        val unlock = request.newBuilder().header("Lock-Token", token).method("UNLOCK", null).build()
        // 仅用本次 LOCK 返回的令牌重试一次，解锁失败不应覆盖原始的读写结果。
        repeat(2) { attempt ->
            try {
                http.newCall(unlock).execute().use { response ->
                    if (response.code !in setOf(423, 500, 502, 503, 504)) return
                }
            } catch (_: IOException) {
                // 网络持续中断时由服务器在锁超时后释放。
            }
            if (attempt == 0) pause(250L)
        }
    }

    private fun readSnapshot(response: Response, allowEmpty: Boolean = false): Journal? {
        if (response.code == 404) return null
        if (!response.isSuccessful) throw responseError(response)
        val body = response.body ?: throw DavException("无法读取 WebDAV 同步文件。")
        val source = body.source()
        if (allowEmpty && !source.request(1)) return null
        if (source.request(MAX_SNAPSHOT_BYTES + 1)) throw DavException("WebDAV 同步文件过大。")
        return try {
            Journal.parse(source.readUtf8())
        } catch (error: JSONException) {
            throw DavException("WebDAV 同步文件格式不正确，请确认所填地址。", error)
        } catch (error: IllegalArgumentException) {
            throw DavException("WebDAV 同步文件格式不正确，请确认所填地址。", error)
        }
    }

    private fun responseError(response: Response): IOException {
        val action = when (response.request.method) {
            "GET" -> "读取文件"
            "PUT" -> "写入文件"
            "LOCK" -> "锁定文件"
            else -> "同步"
        }
        val message = when (response.code) {
            400 -> "WebDAV 请求无效，请检查地址。"
            401 -> "WebDAV 登录失败，请检查用户名和密码。"
            403 -> "WebDAV 拒绝${action}（HTTP 403），请检查文件权限。"
            404, 409 -> "找不到 WebDAV 目录或文件，请检查地址。"
            405, 501 -> "WebDAV 服务器不支持${action}（HTTP ${response.code}）。"
            413 -> "同步文件超出了服务器允许的大小。"
            423 -> return FileLocked(response.request)
            429 -> "WebDAV 请求过于频繁，请稍后重试。"
            507 -> "WebDAV 存储空间不足。"
            else -> "WebDAV ${action}失败（HTTP ${response.code}）。"
        }
        return DavException(message)
    }
}
