package dev.frost819.newbv.sponsorblock.http

import dev.frost819.newbv.sponsorblock.entity.SponsorCategory
import dev.frost819.newbv.sponsorblock.entity.SponsorSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * BilibiliSponsorBlock 片段时间轴接口客户端。
 *
 * 接口兼容上游 SponsorBlock 的 `GET /api/skipSegments`：
 * - 查询：`GET /api/skipSegments?videoID=<BVID>&cid=<CID>&categories=["sponsor"]`
 * - 可带 `origin`（来源标识）与 `x-ext-version`（客户端版本）请求头；
 *   新服务端不强制校验，但部分镜像仍会检查，带上成本为零
 * - 无数据时返回 `404`（部分网关实现会返回 `200 []`），两种情况都按「无片段」处理
 *
 * ## 多节点回退
 *
 * 2026-12 起旧服务端 `bsbsb.top` 已停止服务，社区改为**多节点**部署：一个主节点
 * 加若干镜像，节点地址由 `servers.v4.json` 维护
 * （https://nkbe.top/bilisponsorblock/servers.v4.json）。
 * 单一节点随时可能下线，因此客户端按 [baseUrls] 顺序依次尝试，全部失败才向上抛错。
 * 这与更新包下载的多源回退是同一类问题，但两者的**回退判定不同**：
 * 检查更新失败才回退，而这里「确实没有标注」是有效结果，不应继续试其它节点。
 *
 * 参考文档：https://github.com/BilibiliSponsorBlock/plugin
 *
 * 本类只负责 HTTP 与 JSON 解析，不做缓存与业务过滤，便于单测。
 *
 * @param client 复用的 OkHttpClient（连接池共享，不要在调用处新建）
 * @param baseUrls API 根地址列表，按顺序尝试；默认见 [DEFAULT_BASE_URLS]
 * @param clientOrigin `origin` 请求头取值，标识调用方来源
 * @param clientVersion `x-ext-version` 请求头取值
 * @param onError 解析或请求失败的观测回调，用于把「静默返回空列表」变成可诊断日志
 */
class SponsorBlockApi(
    private val client: OkHttpClient,
    private val baseUrls: List<String> = DEFAULT_BASE_URLS,
    private val clientOrigin: String = DEFAULT_ORIGIN,
    private val clientVersion: String = DEFAULT_VERSION,
    private val onError: (Throwable) -> Unit = {},
) {
    /**
     * 单节点构造，便于单测与自定义部署。
     *
     * @param client 复用的 OkHttpClient
     * @param baseUrl 单个 API 根地址（末尾带斜杠）
     * @param clientOrigin `origin` 请求头取值
     * @param clientVersion `x-ext-version` 请求头取值
     * @param onError 失败观测回调
     */
    constructor(
        client: OkHttpClient,
        baseUrl: String,
        clientOrigin: String = DEFAULT_ORIGIN,
        clientVersion: String = DEFAULT_VERSION,
        onError: (Throwable) -> Unit = {},
    ) : this(client, listOf(baseUrl), clientOrigin, clientVersion, onError)

    companion object {
        /**
         * 官方主节点（SG）。
         *
         * 取自 `servers.v4.json` 中 `role == "primary"` 的节点，排在镜像之前：
         * 主节点是可写入的权威数据源，镜像可能滞后。
         */
        const val PRIMARY_BASE_URL = "https://bsb.prts.cc/api/"

        /**
         * 备用节点，按顺序回退。
         *
         * 不在此处动态拉取 `servers.v4.json`：一是在播放路径上多一次网络往返，
         * 二是配置文件本身也可能不可达。节点失效时随版本发布更新即可。
         *
         * **只收录实测能返回真实数据的节点。** 2026-12-11 对 13 个官方节点用
         * `BV1KNxk6cEKi` 实测（该视频有 1 条 sponsor 标注）：
         * - `bsb.moemc.eu.org` 返回 **404**、`bili.vps-hz2-ali.wzjer.com` 返回
         *   **空数组**——两者健康检查都正常，只是数据未同步；
         * - `bsb.0doo.dev` 连接不通。
         *
         * 这类「健康但无数据」的节点最危险：404 在协议里表示「确实没有标注」，
         * 回退到它会把「节点没同步」误判成「这条视频没有广告」并静默返回空，
         * 用户看到的是功能失效而非报错。宁可少一个节点，也不要这种假阴性。
         */
        val FALLBACK_BASE_URLS =
            listOf(
                // CN-GZ 直连节点，国内网络延迟最低，放在第一位
                "https://120-25-171-215.sslip.io/api/",
                "https://bsb.nkbe.top/api/",
                "https://bsb.mugendaimewtype.com/api/",
                "https://bsb.nekoha149.dpdns.org/api/",
                "https://bsb.yqu.moe/api/",
            )

        /** 默认节点列表：主节点优先，其后依次回退。 */
        val DEFAULT_BASE_URLS: List<String> = listOf(PRIMARY_BASE_URL) + FALLBACK_BASE_URLS

        /** 单次节点请求的总时长上限：节点卡住时尽快换下一个，而不是等满默认超时。 */
        private const val CALL_TIMEOUT_MS = 8_000L

        /** 来源标识：与浏览器扩展的 origin 格式对齐，声明为本项目。 */
        const val DEFAULT_ORIGIN = "dev.frost819.newbv"

        /** 客户端版本，随应用版本演进即可，服务端仅做粗粒度统计。 */
        const val DEFAULT_VERSION = "1.0.0"

        /** 未指定分类时采用的默认查询分类（只取跳过类片段，避免把静音类误当跳过）。 */
        val DEFAULT_CATEGORIES = listOf(SponsorCategory.Sponsor)

        /** 服务端动作类型：跳过。 */
        private const val ACTION_SKIP = "skip"
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            isLenient = true
        }

    /**
     * 请求专用 client：只叠加 `callTimeout`，连接池与 Dispatcher 仍与传入的 client 共享。
     *
     * 节点「连得上但不返回数据」时，默认读超时要等满 10 秒才失败；多节点回退下
     * 这条等待会被放大成几十秒。8 秒足够正常响应，又能让卡死的节点尽快出局。
     */
    private val requestClient =
        client
            .newBuilder()
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

    /**
     * 查询指定视频（可按分 P 过滤）的可跳过片段。
     *
     * 按 [baseUrls] 顺序尝试：节点返回「确实没有标注」（404 或空数组）视为**有效结果**
     * 直接返回，不再试下一个——各节点共享同一份社区数据，为「这条视频没有标注」
     * 再问一遍只是浪费请求。只有网络错误与 5xx 才切下一个节点。
     *
     * @param bvid 视频 BV 号（如 `BV1xx411c7mD`）
     * @param cid 分 P 的 CID；为空时返回该视频所有分 P 的片段
     * @param categories 需要查询的分类，会作为 JSON 数组传给服务端
     * @return 片段列表，按开始时间升序；无数据返回空列表
     * @throws IOException 所有节点都因网络错误或服务端故障失败时抛出，
     *   供上层区分「请求失败」与「确实没有标注」
     */
    suspend fun getSkipSegments(
        bvid: String,
        cid: Long? = null,
        categories: Collection<SponsorCategory> = DEFAULT_CATEGORIES,
    ): List<SponsorSegment> {
        if (bvid.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            var lastError: IOException? = null
            for (baseUrl in baseUrls) {
                try {
                    return@withContext requestSegments(baseUrl, bvid, cid, categories)
                } catch (error: IOException) {
                    // 节点不可达 / 超时 / 5xx：换下一个节点，全部失败后再上抛
                    onError(error)
                    lastError = error
                } catch (error: CancellationException) {
                    // 播放页被销毁等真实取消：必须立刻中断，不能继续尝试剩余节点，
                    // 否则切走页面后还要逐个等完超时
                    throw error
                } catch (error: Throwable) {
                    // JSON 结构异常等非 IO 错误：本节点数据不可用，同样换下一个
                    onError(error)
                }
            }
            throw lastError ?: IOException("SponsorBlock 没有可用的服务节点")
        }
    }

    /**
     * 向单个节点发起查询。
     *
     * @throws IOException 网络层失败，或服务端返回非 404 的错误码（可换节点重试的故障）
     */
    private fun requestSegments(
        baseUrl: String,
        bvid: String,
        cid: Long?,
        categories: Collection<SponsorCategory>,
    ): List<SponsorSegment> {
        val urlBuilder =
            baseUrl
                .toHttpUrl()
                .newBuilder()
                .addPathSegment("skipSegments")
                .addQueryParameter("videoID", bvid)
        if (cid != null && cid > 0L) urlBuilder.addQueryParameter("cid", cid.toString())
        if (categories.isNotEmpty()) urlBuilder.addQueryParameter("categories", categories.toCategoryJson())
        val url = urlBuilder.build()

        val request =
            Request
                .Builder()
                .url(url)
                .header("origin", clientOrigin)
                .header("x-ext-version", clientVersion)
                .header("accept", "application/json")
                .get()
                .build()

        requestClient.newCall(request).execute().use { response ->
            // 404 表示该视频没有任何标注，属于正常结果
            if (response.code == 404) return emptyList()
            // 其余非 2xx 视为节点故障，让上层换节点
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} from $baseUrl")
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            return parseSegments(body, cid)
        }
    }

    /**
     * 解析服务端响应并转换为业务模型。
     *
     * **逐条容错**：整体按 JSON 数组遍历，单条记录字段异常时只丢弃该条并上报
     * [onError]，不影响同一响应里的其它片段。此前一次性反序列化整个数组，
     * 任何一条字段类型不符（例如 `videoDuration` 是小数而模型声明为 `Int`）
     * 都会让整包解析失败，最终表现为「明明有标注、App 却显示没有可跳过片段」。
     *
     * 各镜像的字段**顺序**可能不同（实测某些节点把 `actionType` 与 `category` 换位），
     * 解析必须依赖字段名而非位置——kotlinx.serialization 天然如此，
     * 不要改成手工按下标取值。
     *
     * 过滤规则：
     * - 只保留 `actionType == "skip"` 的片段（`mute` / `full` 不在此处理语义内）
     * - 未知分类直接丢弃，避免新增分类污染列表
     * - 请求指定了 cid 时，丢弃明确属于其它分 P 的片段；服务端未带 cid 的片段保留
     * - 起止时间缺失或非法（end <= start）的片段丢弃
     *
     * @param body 响应 JSON 文本
     * @param requestedCid 请求的分 P CID
     */
    internal fun parseSegments(
        body: String,
        requestedCid: Long?,
    ): List<SponsorSegment> {
        val element =
            runCatching { json.parseToJsonElement(body) }
                .getOrElse { error ->
                    onError(error)
                    return emptyList()
                }
        // 响应不是数组（网关错误页、纯文本等）同样要留痕，避免又一次「静默无片段」
        val array =
            element as? JsonArray
                ?: run {
                    onError(IllegalStateException("响应不是 JSON 数组：${body.take(200)}"))
                    return emptyList()
                }

        return array
            .mapNotNull { entry ->
                runCatching { json.decodeFromJsonElement(SkipSegmentResponse.serializer(), entry) }
                    .getOrElse { error ->
                        onError(error)
                        return@mapNotNull null
                    }.toSegment(requestedCid)
            }.sortedBy { it.startMs }
    }

    private fun SkipSegmentResponse.toSegment(requestedCid: Long?): SponsorSegment? {
        if (actionType != ACTION_SKIP) return null
        val category = SponsorCategory.fromApiName(category) ?: return null
        val start = startSeconds ?: return null
        val end = endSeconds ?: return null
        val startMs = (start * 1000).toLong()
        val endMs = (end * 1000).toLong()
        if (startMs < 0L || endMs <= startMs) return null

        val segmentCid = cid?.toLongOrNull()
        // 服务端在未指定分 P 提交时会写入其它 cid 或留空；请求了具体分 P 时只接受归属不明或同分 P 的片段
        if (requestedCid != null && requestedCid > 0L && segmentCid != null && segmentCid != requestedCid) {
            return null
        }
        return SponsorSegment(
            uuid = uuid,
            startMs = startMs,
            endMs = endMs,
            category = category,
            cid = segmentCid,
            votes = votes,
        )
    }

    /** 把分类集合编码为服务端要求的 JSON 数组字符串（如 `["sponsor","intro"]`）。 */
    private fun Collection<SponsorCategory>.toCategoryJson(): String =
        joinToString(prefix = "[", postfix = "]", separator = ",") { "\"${it.apiName}\"" }
}
