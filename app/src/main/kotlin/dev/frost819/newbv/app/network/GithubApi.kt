package dev.frost819.newbv.app.network

import dev.frost819.newbv.BuildConfig
import dev.frost819.newbv.app.network.entity.GithubRelease
import dev.frost819.newbv.app.network.entity.ReleaseManifest
import dev.frost819.newbv.biliapi.http.util.useSharedBiliClient
import dev.frost819.newbv.core.log.Loggers
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.BrowserUserAgent
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.onDownload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLProtocol
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.jvm.javaio.copyTo
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * 更新包下载源前缀，按顺序尝试；空字符串表示 GitHub 直连（放最后，仅海外网络/代理下可用）。
 *
 * 镜像站可用性经常变动：实测 `ghfast.top` 曾长时间无响应（连接后不返回数据），
 * 单源失败会让所有国内用户卡在 0B 后下载失败，因此保留多个源顺序回退。
 */
internal val DOWNLOAD_SOURCES =
    listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://ghfast.top/",
        "",
    )

/** 构造候选下载地址：镜像前缀依次拼接，最后追加 GitHub 直连地址。 */
internal fun buildDownloadUrls(downloadUrl: String): List<String> =
    DOWNLOAD_SOURCES.map { source -> if (source.isEmpty()) downloadUrl else source + downloadUrl }

/** 下载源标识（仅用于日志）：镜像取域名，直连显示「GitHub 直连」。 */
internal fun downloadSourceLabel(url: String): String {
    val host = url.substringAfter("://").substringBefore('/')
    return if (host == "github.com") "GitHub 直连" else host
}

/** 粗略校验文件是 APK：APK 是 ZIP，必然以 `PK\x03\x04` 开头，用于过滤镜像站的错误页。 */
internal fun File.isApkLike(): Boolean =
    runCatching {
        inputStream().use { input ->
            val header = ByteArray(4)
            input.read(header) == 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }
    }.getOrDefault(false)

/**
 * GitHub Releases API 封装。
 *
 * 用于检查更新和下载 APK。仓库坐标来自 [BuildConfig]，由
 * `AppConfiguration.releaseRepoOwner/releaseRepoName` 注入，不在代码里硬编码，
 * 迁移仓库时只改构建配置一处。关于页展示的仓库地址同样读取这两个值。
 *
 * ## 两条链路各有各的回退策略
 *
 * **检查更新**：直连 `api.github.com` 优先；失败时改用镜像读取随版本上传的
 * [ReleaseManifest] 清单。原因见 [MIRROR_MANIFEST_URL] 注释：公益镜像只代理
 * 文件路径、不代理 API，所以清单必须作为 Release 附件上传。
 *
 * **下载 APK**：按 [DOWNLOAD_SOURCES] 顺序依次尝试各镜像（镜像在国内可用性更好），
 * 最后才落到 GitHub 直连（issue #342：单一镜像失效会让所有用户卡在 0B）。
 * 单个源失败（超时、HTTP 错误、内容不是 APK、长度不符）就换下一个。
 */
object GithubApi {
    /** 发布仓库 owner。 */
    const val OWNER: String = BuildConfig.RELEASE_REPO_OWNER

    /** 发布仓库名。 */
    const val REPO: String = BuildConfig.RELEASE_REPO_NAME

    /** 仓库主页地址，供关于页展示。 */
    val REPO_HTML_URL: String get() = "https://github.com/$OWNER/$REPO"

    /**
     * 镜像侧的版本清单地址。
     *
     * `releases/latest/download/<name>` 是 GitHub 的固定语义路径：`latest` 会被解析为
     * 当前最新 Release，所以这个 URL 无需知道具体版本号即可指向最新清单。
     * 每个版本发版时都会把同名的 `latest.json` 作为附件上传（见 release.yml）。
     */
    private val MIRROR_MANIFEST_URL: String
        get() =
            "${DOWNLOAD_SOURCES.first()}https://github.com/$OWNER/$REPO" +
                "/releases/latest/download/$MANIFEST_ASSET_NAME"

    /** 清单附件文件名，需与 CI 上传的名字一致。 */
    const val MANIFEST_ASSET_NAME = "latest.json"

    /** 单次下载尝试的连接超时：镜像站不可用时尽快切下一个源。 */
    private const val CONNECT_TIMEOUT_MS = 10_000L

    /** 单次读超时：镜像站「连上但不给数据」时（卡 0B）能主动放弃。 */
    private const val SOCKET_TIMEOUT_MS = 20_000L

    /** 单个源的下载总时长上限，避免极慢节点一直占着不放。 */
    private const val REQUEST_TIMEOUT_MS = 10 * 60 * 1000L

    private val logger = Loggers.get("GithubApi")

    private val json =
        Json {
            coerceInputValues = true
            ignoreUnknownKeys = true
            prettyPrint = true
        }

    private val client: HttpClient =
        HttpClient(OkHttp) {
            engine {
                useSharedBiliClient()
            }
            BrowserUserAgent()
            // 没有安装 HttpTimeout 时，downloadFrom 里的 per-request timeout 不会生效
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
            }
            install(ContentNegotiation) {
                json(json)
            }
            install(ContentEncoding) {
                deflate(1.0f)
                gzip(0.9f)
            }
            defaultRequest {
                url {
                    protocol = URLProtocol.HTTPS
                    host = "api.github.com"
                }
            }
        }

    /**
     * 获取最新 Release（非预发布）。
     *
     * 先直连 GitHub API；直连失败时自动回退到镜像清单（见 [MIRROR_MANIFEST_URL]）。
     * 两路都失败才抛出原始异常。
     *
     * @throws NoReleasePublishedException 仓库存在但尚未发布任何 Release
     *   （GitHub 对「无 Release」与「仓库不存在」都返回 404，需按响应体区分）
     * @throws IllegalStateException 其它 API 错误
     */
    suspend fun getLatestBuild(): GithubRelease =
        runCatching { fetchLatestFromApi() }
            .getOrElse { apiError ->
                // 「尚未发版」是确定结论，不是网络问题，不必再试镜像
                if (apiError is NoReleasePublishedException) throw apiError
                logger.warn(apiError) { "直连 GitHub API 失败，改用镜像清单" }
                runCatching { fetchLatestFromMirror() }
                    .getOrElse { throw apiError }
            }

    /** 直连 GitHub API 获取最新 Release。 */
    private suspend fun fetchLatestFromApi(): GithubRelease {
        val response = client.get("repos/$OWNER/$REPO/releases/latest").bodyAsText()
        if (isNotFound(response)) throw NoReleasePublishedException()
        checkErrorMessage(response)
        return json.decodeFromString(response)
    }

    /**
     * 从镜像读取版本清单并转换为 [GithubRelease]。
     *
     * 清单只含检查更新必需的字段，这里补齐 UI 会读到的部分。
     */
    private suspend fun fetchLatestFromMirror(): GithubRelease {
        val response =
            client
                .get(MIRROR_MANIFEST_URL) {
                    // 镜像按 URL 路径转发，不能复用默认的 api.github.com host
                    header("Accept", "application/json")
                }.bodyAsText()

        val manifest =
            runCatching { json.decodeFromString<ReleaseManifest>(response) }
                .getOrElse {
                    error("镜像清单解析失败，响应内容：${response.take(200)}")
                }

        return manifest.toGithubRelease()
    }

    /** 把镜像清单转换成与 API 响应同形的模型，避免上层改动。 */
    private fun ReleaseManifest.toGithubRelease(): GithubRelease {
        val apkUrl = "https://github.com/$OWNER/$REPO/releases/download/$tagName/$apkName"
        return GithubRelease(
            assets =
                listOf(
                    GithubRelease.Asset(
                        browserDownloadUrl = apkUrl,
                        contentType = "application/vnd.android.package-archive",
                        downloadCount = 0,
                        id = 0,
                        name = apkName,
                        size = apkSize.toInt(),
                        state = "uploaded",
                        url = apkUrl,
                    ),
                ),
            assetsUrl = "",
            body = body,
            createdAt = publishedAt,
            draft = false,
            htmlUrl = "$REPO_HTML_URL/releases/tag/$tagName",
            id = 0,
            name = "newBV $versionName",
            prerelease = false,
            publishedAt = publishedAt,
            tagName = tagName,
            tarballUrl = "",
            targetCommitish = "",
            uploadUrl = "",
            url = "",
            zipballUrl = "",
        )
    }

    /** 获取所有 Releases。 */
    suspend fun getReleases(
        pageSize: Int = 30,
        page: Int = 1,
    ): List<GithubRelease> {
        val response =
            client
                .get("repos/$OWNER/$REPO/releases") {
                    parameter("per_page", pageSize)
                    parameter("page", page)
                }.bodyAsText()
        checkErrorMessage(response)
        return json.decodeFromString(response)
    }

    /**
     * 下载 Release 中的 APK 附件。
     *
     * 按 [buildDownloadUrls] 的顺序依次尝试镜像，单个源失败（超时、HTTP 错误、
     * 内容不是 APK、下载不完整）时自动切换下一个源。换源对用户不可见：界面上只有
     * 连续进度，切换过程只写入日志，便于事后排查镜像可用性。
     *
     * 每次换源前会删除已写入的部分文件，否则会把两次下载的内容拼成损坏的 APK。
     *
     * @param release Release 信息。
     * @param file 目标文件路径。
     * @param onProgress 下载进度回调（已下载字节, 总字节）。
     */
    suspend fun downloadUpdate(
        release: GithubRelease,
        file: File,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        val downloadUrl =
            release.assets
                .firstOrNull {
                    it.name.contains("release") || it.name.contains("alpha")
                }?.browserDownloadUrl
                ?: throw IllegalStateException("Didn't find download url")

        var lastError: Throwable? = null
        for (url in buildDownloadUrls(downloadUrl)) {
            logger.info { "下载更新：${downloadSourceLabel(url)} $url" }
            try {
                downloadFrom(url, file, onProgress)
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logger.warn(error) { "下载更新失败，切换下载源：$url" }
                lastError = error
                // 清掉本次尝试写入的部分内容，避免下一个源接着写拼出损坏文件
                runCatching { if (file.exists()) file.delete() }
            }
        }
        throw IllegalStateException("所有下载源均下载失败，请稍后重试", lastError)
    }

    /** 从单个地址下载到 [file]；HTTP 错误、长度不符或内容不是 APK 时抛出异常交由上层换源。 */
    private suspend fun downloadFrom(
        url: String,
        file: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ) {
        client
            .prepareRequest {
                url(url)
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = SOCKET_TIMEOUT_MS
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                }
                onDownload { downloaded, total ->
                    onProgress(downloaded, total ?: 0)
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    error("HTTP ${response.status.value}")
                }
                val expected = response.contentLength() ?: 0
                val written =
                    file.outputStream().use { output ->
                        response.bodyAsChannel().copyTo(output)
                    }
                if (expected > 0 && written != expected) {
                    error("下载不完整：$written/$expected")
                }
            }
        check(file.isApkLike()) { "下载内容不是 APK" }
    }

    /**
     * 判断响应是否为 GitHub 的 404 错误体。
     *
     * `internal` 仅为便于单测覆盖：迁移仓库后「尚无 Release」会一直返回 404，
     * 这条判定如果失效，UI 会把「还没发版」误报成网络故障。
     */
    internal fun isNotFound(data: String): Boolean {
        val element = runCatching { json.parseToJsonElement(data) }.getOrNull() as? JsonObject ?: return false
        return element.jsonObject["status"]?.jsonPrimitive?.content == "404"
    }

    private fun checkErrorMessage(data: String) {
        val responseElement = json.parseToJsonElement(data)
        if (responseElement !is JsonObject) return
        val responseObject = responseElement.jsonObject
        if (responseObject["message"] != null) {
            error(responseObject["message"]!!.jsonPrimitive.content)
        }
    }
}

/**
 * 发布仓库尚未发布任何 Release。
 *
 * 新建 / 迁移后的仓库在首次打 tag 发版前会一直返回该状态，
 * 与网络故障、仓库不存在等错误区分开，便于 UI 给出准确提示。
 */
class NoReleasePublishedException : IllegalStateException("${GithubApi.OWNER}/${GithubApi.REPO} 尚未发布任何 Release")
