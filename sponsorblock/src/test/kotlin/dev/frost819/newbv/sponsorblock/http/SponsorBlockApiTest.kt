package dev.frost819.newbv.sponsorblock.http

import com.google.common.truth.Truth.assertThat
import dev.frost819.newbv.sponsorblock.entity.SponsorCategory
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * [SponsorBlockApi] 的单元测试。
 *
 * 用自定义 [Interceptor] 拦截请求，断言 URL/请求头并返回构造的响应，
 * 不依赖真实网络。
 */
class SponsorBlockApiTest {
    private companion object {
        /** 单节点构造用的固定地址，避免默认多节点列表干扰 URL 断言。 */
        const val TEST_BASE_URL = "https://bsb.test/api/"
    }

    private class CapturingInterceptor(
        private val body: String,
        private val code: Int = 200,
    ) : Interceptor {
        var capturedRequest: Request? = null

        override fun intercept(chain: Interceptor.Chain): Response {
            capturedRequest = chain.request()
            return Response
                .Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(body.toResponseBody(null))
                .build()
        }
    }

    private fun apiWith(
        body: String,
        code: Int = 200,
    ): Pair<SponsorBlockApi, CapturingInterceptor> {
        val interceptor = CapturingInterceptor(body, code)
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        // 显式固定单节点：默认构造会带一整串回退节点，虽被拦截器挡住但语义不清晰
        return SponsorBlockApi(client, baseUrl = TEST_BASE_URL) to interceptor
    }

    @Test
    fun `getSkipSegments sends videoID cid and categories`() =
        runTest {
            val (api, interceptor) = apiWith("[]")

            api.getSkipSegments(bvid = "BV1bY4y1v7Mb", cid = 564881041L)

            val url = requireNotNull(interceptor.capturedRequest).url
            assertThat(url.encodedPath).isEqualTo("/api/skipSegments")
            assertThat(url.queryParameter("videoID")).isEqualTo("BV1bY4y1v7Mb")
            assertThat(url.queryParameter("cid")).isEqualTo("564881041")
            assertThat(url.queryParameter("categories")).isEqualTo("[\"sponsor\"]")
        }

    @Test
    fun `getSkipSegments sends origin and version headers`() =
        runTest {
            val (api, interceptor) = apiWith("[]")

            api.getSkipSegments(bvid = "BV1bY4y1v7Mb")

            val request = requireNotNull(interceptor.capturedRequest)
            assertThat(request.header("origin")).isEqualTo(SponsorBlockApi.DEFAULT_ORIGIN)
            assertThat(request.header("x-ext-version")).isEqualTo(SponsorBlockApi.DEFAULT_VERSION)
        }

    @Test
    fun `getSkipSegments omits cid when null`() =
        runTest {
            val (api, interceptor) = apiWith("[]")

            api.getSkipSegments(bvid = "BV1bY4y1v7Mb", cid = null)

            assertThat(requireNotNull(interceptor.capturedRequest).url.queryParameter("cid")).isNull()
        }

    @Test
    fun `getSkipSegments parses segment list sorted by start time`() =
        runTest {
            val (api, _) =
                apiWith(
                    """
                    [
                      {"cid":"564881041","category":"sponsor","actionType":"skip","segment":[61.609,75.363],
                       "UUID":"b","videoDuration":679,"locked":0,"votes":24},
                      {"cid":"564881041","category":"sponsor","actionType":"skip","segment":[18.913,32.876],
                       "UUID":"a","videoDuration":679,"locked":0,"votes":26}
                    ]
                    """.trimIndent(),
                )

            val segments = api.getSkipSegments(bvid = "BV1bY4y1v7Mb", cid = 564881041L)

            assertThat(segments).hasSize(2)
            assertThat(segments[0].uuid).isEqualTo("a")
            assertThat(segments[0].startMs).isEqualTo(18_913L)
            assertThat(segments[0].endMs).isEqualTo(32_876L)
            assertThat(segments[0].category).isEqualTo(SponsorCategory.Sponsor)
            assertThat(segments[1].uuid).isEqualTo("b")
        }

    @Test
    fun `getSkipSegments returns empty list on 404`() =
        runTest {
            val (api, _) = apiWith(body = "not found", code = 404)

            val segments = api.getSkipSegments(bvid = "BV1xx411c7mD")

            assertThat(segments).isEmpty()
        }

    @Test
    fun `getSkipSegments returns empty list on malformed json`() =
        runTest {
            val (api, _) = apiWith(body = "<html>error</html>")

            val segments = api.getSkipSegments(bvid = "BV1bY4y1v7Mb")

            assertThat(segments).isEmpty()
        }

    @Test
    fun `getSkipSegments returns empty list for blank bvid`() =
        runTest {
            val (api, interceptor) = apiWith("[]")

            val segments = api.getSkipSegments(bvid = "  ")

            assertThat(segments).isEmpty()
            assertThat(interceptor.capturedRequest).isNull()
        }

    @Test
    fun `parseSegments drops mute action type`() {
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [{"cid":"1","category":"sponsor","actionType":"mute","segment":[1,2],"UUID":"m"}]
                    """.trimIndent(),
                requestedCid = 1L,
            )

        assertThat(segments).isEmpty()
    }

    @Test
    fun `parseSegments drops unknown category`() {
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [{"cid":"1","category":"brandNew","actionType":"skip","segment":[1,2],"UUID":"u"}]
                    """.trimIndent(),
                requestedCid = 1L,
            )

        assertThat(segments).isEmpty()
    }

    @Test
    fun `parseSegments drops segments belonging to other cid`() {
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [{"cid":"999","category":"sponsor","actionType":"skip","segment":[1,2],"UUID":"other"}]
                    """.trimIndent(),
                requestedCid = 1L,
            )

        assertThat(segments).isEmpty()
    }

    @Test
    fun `parseSegments keeps segments without cid when cid requested`() {
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [{"category":"sponsor","actionType":"skip","segment":[1,2],"UUID":"global"}]
                    """.trimIndent(),
                requestedCid = 1L,
            )

        assertThat(segments).hasSize(1)
        assertThat(segments[0].cid).isNull()
    }

    @Test
    fun `parseSegments drops invalid time range`() {
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [
                      {"category":"sponsor","actionType":"skip","segment":[10,10],"UUID":"zero"},
                      {"category":"sponsor","actionType":"skip","segment":[20,10],"UUID":"reverse"},
                      {"category":"sponsor","actionType":"skip","segment":[],"UUID":"empty"}
                    ]
                    """.trimIndent(),
                requestedCid = null,
            )

        assertThat(segments).isEmpty()
    }

    @Test
    fun `getSkipSegments encodes multiple categories`() =
        runTest {
            val (api, interceptor) = apiWith("[]")

            api.getSkipSegments(
                bvid = "BV1bY4y1v7Mb",
                categories = listOf(SponsorCategory.Sponsor, SponsorCategory.Intro),
            )

            assertThat(requireNotNull(interceptor.capturedRequest).url.queryParameter("categories"))
                .isEqualTo("[\"sponsor\",\"intro\"]")
        }

    @Test
    fun `parseSegments accepts real response with fractional videoDuration`() {
        // 回归：服务端 videoDuration 是小数（1013.525），模型曾声明为 Int，
        // 导致反序列化抛 JsonDecodingException、整包被吞成空列表，
        // 表现为「有标注却显示没有可跳过片段」。
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [{"cid":"43197532586","category":"sponsor","actionType":"skip","segment":[286.8,409.92],
                      "UUID":"b703302c1e8ff9184bc538cffca0071278572bd53301ac64e80000919f2626047",
                      "videoDuration":1013.525,"locked":0,"votes":0,"description":""}]
                    """.trimIndent(),
                requestedCid = 43_197_532_586L,
            )

        assertThat(segments).hasSize(1)
        assertThat(segments[0].startMs).isEqualTo(286_800L)
        assertThat(segments[0].endMs).isEqualTo(409_920L)
        assertThat(segments[0].category).isEqualTo(SponsorCategory.Sponsor)
        assertThat(segments[0].cid).isEqualTo(43_197_532_586L)
    }

    @Test
    fun `parseSegments keeps good entries when one entry has wrong field type`() {
        // 逐条容错：单条字段类型异常只丢弃该条，不能连带清空同响应里的合法片段
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [
                      {"cid":"1","category":"sponsor","actionType":"skip","segment":[1,2],"UUID":"ok"},
                      {"cid":"1","category":"sponsor","actionType":"skip","segment":"broken","UUID":"bad"},
                      {"cid":"1","category":"intro","actionType":"skip","segment":[5,6],"UUID":"ok2"}
                    ]
                    """.trimIndent(),
                requestedCid = 1L,
            )

        assertThat(segments.map { it.uuid }).containsExactly("ok", "ok2").inOrder()
    }

    @Test
    fun `parseSegments reports parse failure through onError`() {
        val errors = mutableListOf<Throwable>()
        val client = OkHttpClient.Builder().addInterceptor(CapturingInterceptor("[]")).build()
        val api = SponsorBlockApi(client, onError = { errors += it })

        val segments = api.parseSegments(body = "<html>not json</html>", requestedCid = 1L)

        assertThat(segments).isEmpty()
        assertThat(errors).hasSize(1)
    }

    @Test
    fun `parseSegments reports per-entry failure without failing the batch`() {
        val errors = mutableListOf<Throwable>()
        val client = OkHttpClient.Builder().addInterceptor(CapturingInterceptor("[]")).build()
        val api = SponsorBlockApi(client, onError = { errors += it })

        val segments =
            api.parseSegments(
                body =
                    """
                    [
                      {"category":"sponsor","actionType":"skip","segment":[1,2],"UUID":"ok"},
                      {"category":"sponsor","actionType":"skip","segment":"broken","UUID":"bad"}
                    ]
                    """.trimIndent(),
                requestedCid = null,
            )

        assertThat(segments.map { it.uuid }).containsExactly("ok")
        assertThat(errors).hasSize(1)
    }

    // ── 多节点回退 ──────────────────────────────────────────

    /** 按 host 依次返回预设响应的拦截器，用于验证节点回退顺序。 */
    private class RoutedInterceptor(
        private val routes: Map<String, Pair<Int, String>>,
    ) : Interceptor {
        val hosts = mutableListOf<String>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val host = chain.request().url.host
            hosts += host
            val (code, body) = routes[host] ?: (500 to "no route")
            return Response
                .Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("routed")
                .body(body.toResponseBody(null))
                .build()
        }
    }

    @Test
    fun `getSkipSegments falls back to next node when primary fails`() =
        runTest {
            val body =
                """
                [{"cid":"1","category":"sponsor","actionType":"skip","segment":[1,2],"UUID":"ok"}]
                """.trimIndent()
            val interceptor =
                RoutedInterceptor(
                    mapOf(
                        "primary.test" to (503 to "unavailable"),
                        "mirror.test" to (200 to body),
                    ),
                )
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val api =
                SponsorBlockApi(
                    client = client,
                    baseUrls = listOf("https://primary.test/api/", "https://mirror.test/api/"),
                )

            val segments = api.getSkipSegments(bvid = "BV1bY4y1v7Mb")

            // 主节点 503 属于节点故障，应换镜像；顺序必须是从主到备
            assertThat(interceptor.hosts).containsExactly("primary.test", "mirror.test").inOrder()
            assertThat(segments.map { it.uuid }).containsExactly("ok")
        }

    @Test
    fun `getSkipSegments does not try other nodes when first returns no data`() =
        runTest {
            // 404 是「这条视频确实没有标注」的有效结论，各节点共享同一份数据，
            // 换节点再问一遍纯属浪费请求
            val interceptor =
                RoutedInterceptor(
                    mapOf(
                        "primary.test" to (404 to "not found"),
                        "mirror.test" to (200 to "[]"),
                    ),
                )
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val api =
                SponsorBlockApi(
                    client = client,
                    baseUrls = listOf("https://primary.test/api/", "https://mirror.test/api/"),
                )

            val segments = api.getSkipSegments(bvid = "BV1bY4y1v7Mb")

            assertThat(segments).isEmpty()
            assertThat(interceptor.hosts).containsExactly("primary.test")
        }

    @Test
    fun `getSkipSegments throws IOException when every node fails`() =
        runTest {
            val interceptor =
                RoutedInterceptor(
                    mapOf(
                        "primary.test" to (503 to "down"),
                        "mirror.test" to (502 to "down"),
                    ),
                )
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val api =
                SponsorBlockApi(
                    client = client,
                    baseUrls = listOf("https://primary.test/api/", "https://mirror.test/api/"),
                )

            // 上抛 IOException，让 ViewModel 能区分「请求失败」与「确实没有标注」
            val error =
                runCatching { api.getSkipSegments(bvid = "BV1bY4y1v7Mb") }.exceptionOrNull()

            assertThat(error).isInstanceOf(IOException::class.java)
            assertThat(interceptor.hosts).hasSize(2)
        }

    @Test
    fun `getSkipSegments rethrows cancellation instead of trying remaining nodes`() =
        runTest {
            // 播放页被销毁时协程被取消。若把 CancellationException 当成节点故障吞掉，
            // 客户端会继续尝试剩余节点，每个都要等满超时，白白拖住取消流程。
            val interceptor =
                object : Interceptor {
                    val hosts = mutableListOf<String>()

                    override fun intercept(chain: Interceptor.Chain): Response {
                        hosts += chain.request().url.host
                        throw kotlinx.coroutines.CancellationException("页面已关闭")
                    }
                }
            val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
            val api =
                SponsorBlockApi(
                    client = client,
                    baseUrls = listOf("https://a.test/api/", "https://b.test/api/", "https://c.test/api/"),
                )

            val error =
                runCatching { api.getSkipSegments(bvid = "BV1bY4y1v7Mb") }.exceptionOrNull()

            assertThat(error).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
            // 只有第一个节点被访问即中断，不再继续回退
            assertThat(interceptor.hosts).hasSize(1)
        }

    @Test
    fun `default base urls put primary first and include fallbacks`() {
        assertThat(SponsorBlockApi.DEFAULT_BASE_URLS.first())
            .isEqualTo(SponsorBlockApi.PRIMARY_BASE_URL)
        // 单一节点下线在城市网络里很常见，必须保留多个备用
        assertThat(SponsorBlockApi.DEFAULT_BASE_URLS.size).isAtLeast(3)
        assertThat(SponsorBlockApi.DEFAULT_BASE_URLS).containsNoDuplicates()
        // 全部节点都是 HTTPS 根地址且以 / 结尾，拼接路径时不会丢掉分隔符
        assertThat(SponsorBlockApi.DEFAULT_BASE_URLS.all { it.startsWith("https://") && it.endsWith("/") })
            .isTrue()
    }

    @Test
    fun `default base urls exclude nodes known to serve stale or no data`() {
        // 回归：2026-12-11 实测这几个官方节点「健康检查正常但数据未同步」——
        // moemc 对已知有标注的视频返回 404、wzjer 返回空数组、0doo 连接不通。
        // 回退到它们会把「节点没同步」误判成「这条视频没有广告」并静默返回空，
        // 用户看到的是功能失效而不是报错，比多一个节点更糟。
        val staleHosts =
            listOf(
                "bsb.moemc.eu.org",
                "bili.vps-hz2-ali.wzjer.com",
                "bsb.0doo.dev",
            )

        for (host in staleHosts) {
            assertThat(SponsorBlockApi.DEFAULT_BASE_URLS.any { it.contains(host) }).isFalse()
        }
    }

    @Test
    fun `parseSegments tolerates reordered json fields across mirrors`() {
        // 实测某些镜像返回的字段顺序不同（actionType 与 category 换位），
        // 解析必须靠字段名而不是位置
        val (api, _) = apiWith("[]")

        val segments =
            api.parseSegments(
                body =
                    """
                    [{"UUID":"reordered","actionType":"skip","category":"sponsor","cid":"1",
                      "segment":[3,4],"videoDuration":100,"votes":0}]
                    """.trimIndent(),
                requestedCid = 1L,
            )

        assertThat(segments).hasSize(1)
        assertThat(segments[0].uuid).isEqualTo("reordered")
        assertThat(segments[0].category).isEqualTo(SponsorCategory.Sponsor)
    }
}
