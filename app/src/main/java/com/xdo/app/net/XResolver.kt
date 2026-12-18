package com.xdo.app.net

import com.xdo.app.data.QualityOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ResolvedVideo(
    val index: Int,
    val posterUrl: String?,
    val durationMs: Long?,
    val qualities: List<QualityOption>,
)

sealed class ResolveResult {
    data class Success(
        val authorName: String,
        val handle: String,
        val text: String,
        val videos: List<ResolvedVideo>,
        /** true 表示主推文本身无视频，视频来自该推文引用的推文 */
        val fromQuote: Boolean = false,
    ) : ResolveResult() {
        val posterUrl: String? get() = videos.firstOrNull()?.posterUrl
        val durationMs: Long? get() = videos.firstOrNull()?.durationMs
        val qualities: List<QualityOption> get() = videos.firstOrNull()?.qualities ?: emptyList()
    }

    data class Failure(val message: String) : ResolveResult()
}

object XResolver {

    // 代理/境外网络下，复用坏连接或服务器「半开」连接会导致 read 永远等不到 EOF。
    // retryOnConnectionFailure(false) 避免把坏连接重试复用；timeout 兜底。
    // B16：callTimeout 是「单次调用总时长」硬上限，阻塞 execute() 也会被 OkHttp 自身掐断，
    // 不再依赖协程 withTimeout（它无法中断阻塞调用）。
    // N-01：从全局基座派生（共享连接池：解析阶段建好的 twimg TLS 连接，下载时可直接复用）
    private val client: OkHttpClient = Net.builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** HLS 变体播放列表专用短超时客户端 */
    private val hlsClient: OkHttpClient = Net.builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private const val UA = Net.BROWSER_UA

    private const val SYNDICATION_URL =
        "https://cdn.syndication.twimg.com/tweet-result?id=%s&lang=en&token=%d"

    /** 带硬超时的解析：任何卡死都会在 HARD_TIMEOUT 内转为失败，绝不死转圈 */
    private const val HARD_TIMEOUT_MS = 12_000L

    /** 备用通道（fxtwitter）独立短超时，避免拖死整体解析 */
    private const val FALLBACK_TIMEOUT_MS = 6_000L

    /** 主通道结果：Ok=成功；NoVideo=数据完好但无视频（可信，不试备用）；Blocked=被拦截/异常（试备用） */
    internal sealed class PrimaryResult {
        data class Ok(val r: ResolveResult.Success) : PrimaryResult()
        object NoVideo : PrimaryResult()
        object Blocked : PrimaryResult()
    }

    /**
     * 解析推文元数据。
     *
     * 双通道策略：
     * 1) 主通道 X 官方 syndication（公开匿名）；
     * 2) 主通道被拦截（tombstone / error / 异常）时，自动切换到免费匿名备用通道
     *    fxtwitter（实测对 syndication 拦截的公开推文可正常返回视频直链）。
     *
     * 注意：syndication 的 tombstone 并不代表「该推文需要登录」——
     * 它也会拦截大量正常公开推文；X 登录 Cookie 无法改变该行为，全程无需登录。
     */
    suspend fun resolve(tweetId: String): ResolveResult =
        withContext(Dispatchers.IO) {
            // B16：真实截止时间。HLS 变体解析前检查剩余预算，超预算直接跳过（兜底单选项）
            val deadline = System.currentTimeMillis() + HARD_TIMEOUT_MS
            try {
                withTimeout(HARD_TIMEOUT_MS + 4_000L) {
                    val primary = fetchSyndication(tweetId, deadline)
                    when (primary) {
                        is PrimaryResult.Ok -> return@withTimeout primary.r
                        is PrimaryResult.NoVideo -> {
                            return@withTimeout ResolveResult.Failure("该推文没有视频")
                        }
                        // 通道被拦截：走备用通道
                        PrimaryResult.Blocked -> {
                            val fallback = fetchFxtwitter(tweetId)
                            if (fallback != null) return@withTimeout fallback
                            // 备用通道也失败：给出不误导用户的提示
                            return@withTimeout ResolveResult.Failure(
                                "该推文暂时无法解析（X 未公开视频数据）。可稍后重试，或到浏览器打开确认是否删除/受限"
                            )
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                ResolveResult.Failure("解析超时（12s），请检查网络或代理后重试")
            } catch (e: Exception) {
                ResolveResult.Failure(e.message ?: "网络异常")
            }
        }

    /** 主通道：X syndication。tombstone/error/HTTP 失败返回 Blocked（交给备用通道） */
    private suspend fun fetchSyndication(tweetId: String, deadline: Long): PrimaryResult {
        try {
            val url = SYNDICATION_URL.format(tweetId, (10000..99999).random())
            val req = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return PrimaryResult.Blocked
                val body = resp.body ?: return PrimaryResult.Blocked
                val text = safeRead(body)
                if (text.isBlank()) return PrimaryResult.Blocked
                return parseSyndicationJson(JSONObject(text), deadline)
            }
        } catch (e: Exception) {
            // 网络类异常视为通道不可用，交给备用通道再试一次
            return PrimaryResult.Blocked
        }
    }

    /**
     * 解析 Syndication 推文 JSON：
     * 1) 优先从主推文 mediaDetails 提取全部视频/GIF，其次回退顶层 video 字段；
     * 2) 主推文无视频时，继续检查 quoted_tweet（引用推文）中的视频；
     * 3) 异常结构（tombstone/error/errors/非 Tweet）返回 Blocked 交给备用通道。
     */
    internal fun parseSyndicationJson(json: JSONObject, deadline: Long): PrimaryResult {
        if (json.has("error")) return PrimaryResult.Blocked
        // X 对匿名/受限访问返回 {"__typename":"Tweet","tombstone":{}}，不含内容。
        if (json.has("tombstone")) return PrimaryResult.Blocked
        // B17：errors 数组（{"errors":[...]}）等异常结构也是被拦截，不是「无视频」
        if (json.has("errors")) return PrimaryResult.Blocked
        val typename = json.optString("__typename", "")
        if (typename.isNotBlank() && !typename.equals("tweet", ignoreCase = true)) {
            return PrimaryResult.Blocked
        }

        val mainVideos = extractSyndicationVideos(json, deadline)
            ?: return PrimaryResult.Blocked // video 对象存在但无 variants：结构异常，交备用通道

        val (videos, fromQuote, textSource) = if (mainVideos.isNotEmpty()) {
            Triple(mainVideos, false, json)
        } else {
            val quoted = json.optJSONObject("quoted_tweet")
            val quotedVideos = quoted?.let { extractSyndicationVideos(it, deadline) }.orEmpty()
            if (quotedVideos.isNotEmpty()) {
                Triple(quotedVideos, true, quoted ?: json)
            } else {
                // 只有确认为正常 Tweet 结构（有 text/user 字段）才判定「确实无视频」；
                // 其余异常结构（TweetUnavailable、空对象等）视为被拦截 → 走备用通道
                val hasTweetShape = json.has("text") || json.has("user")
                return if (hasTweetShape) PrimaryResult.NoVideo else PrimaryResult.Blocked
            }
        }

        val user = json.optJSONObject("user") ?: textSource.optJSONObject("user")
        val mainText = json.optString("text", "").trim()
        val displayText = mainText.ifBlank { textSource.optString("text", "").trim() }.take(120)
        return PrimaryResult.Ok(
            ResolveResult.Success(
                authorName = user?.optString("name", "未知用户")?.ifBlank { "未知用户" } ?: "未知用户",
                handle = user?.optString("screen_name", "") ?: "",
                text = displayText,
                videos = videos,
                fromQuote = fromQuote,
            )
        )
    }

    /**
     * 从单条 Syndication 推文 JSON 提取全部视频。
     * 返回 null 表示顶层 video 结构异常（有 video 无 variants），应走备用通道。
     */
    private fun extractSyndicationVideos(tweetJson: JSONObject, deadline: Long): List<ResolvedVideo>? {
        val out = ArrayList<ResolvedVideo>()
        val mediaDetails = tweetJson.optJSONArray("mediaDetails")
        if (mediaDetails != null) {
            for (i in 0 until mediaDetails.length()) {
                val item = mediaDetails.optJSONObject(i) ?: continue
                val type = item.optString("type", "")
                if (!type.equals("video", ignoreCase = true) &&
                    !type.equals("animated_gif", ignoreCase = true)
                ) {
                    continue
                }
                val videoInfo = item.optJSONObject("video_info") ?: continue
                val variants = videoInfo.optJSONArray("variants") ?: continue
                val qualities = parseVariants(variants, deadline)
                if (qualities.isEmpty()) continue
                val posterUrl = item.optString("media_url_https").takeIf { it.isNotBlank() }
                val durationMs = videoInfo.optLong("duration_millis").takeIf { it > 0 }
                out.add(
                    ResolvedVideo(
                        index = out.size,
                        posterUrl = posterUrl,
                        durationMs = durationMs,
                        qualities = qualities,
                    )
                )
            }
        }
        if (out.isNotEmpty()) return out

        // 回退：老/精简响应里只有顶层 video 对象
        val video = tweetJson.optJSONObject("video") ?: return emptyList()
        val variants = video.optJSONArray("variants") ?: return null
        val qualities = parseVariants(variants, deadline)
        if (qualities.isEmpty()) return emptyList()
        return listOf(
            ResolvedVideo(
                index = 0,
                posterUrl = video.optString("poster").takeIf { it.isNotBlank() },
                durationMs = video.optLong("durationMs").takeIf { it > 0 },
                qualities = qualities,
            )
        )
    }

    /** 备用通道内部结果：Found=拿到视频；NoVideo=数据完好但确实无视频；Unavailable=通道不可用 */
    internal sealed class FxtOutcome {
        data class Found(val r: ResolveResult.Success) : FxtOutcome()
        object NoVideo : FxtOutcome()
        object Unavailable : FxtOutcome()
    }

    /**
     * 备用通道：fxtwitter（免登录、免 Key 的第三方聚合）。
     * 返回 null 表示该通道也不可用；「确实无视频」时返回 Failure。
     */
    private suspend fun fetchFxtwitter(tweetId: String): ResolveResult? {
        val deadline = System.currentTimeMillis() + FALLBACK_TIMEOUT_MS
        val outcome: FxtOutcome = try {
            withTimeout(FALLBACK_TIMEOUT_MS) {
                val url = "https://api.fxtwitter.com/status/$tweetId"
                val req = Request.Builder().url(url)
                    .header("User-Agent", UA)
                    .build()
                // 用短超时客户端（callTimeout 4s），阻塞调用也受硬限制，不会拖穿 withTimeout
                hlsClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use FxtOutcome.Unavailable
                    val text = safeRead(resp.body ?: return@use FxtOutcome.Unavailable)
                    parseFxtwitterJson(JSONObject(text), deadline)
                }
            }
        } catch (e: Exception) {
            FxtOutcome.Unavailable
        }
        return when (outcome) {
            is FxtOutcome.Found -> outcome.r
            FxtOutcome.NoVideo -> ResolveResult.Failure("该推文没有视频")
            FxtOutcome.Unavailable -> null
        }
    }

    /**
     * 解析 FxTwitter API 响应：支持多视频（media.videos 全部元素 + 各自 variants），
     * 主推文无视频时自动回退解析 quote（引用推文）。
     */
    internal fun parseFxtwitterJson(json: JSONObject, deadline: Long): FxtOutcome {
        if (json.optInt("code") != 200) return FxtOutcome.Unavailable
        val tweet = json.optJSONObject("tweet") ?: return FxtOutcome.Unavailable

        val mainVideos = extractFxtwitterVideos(tweet, deadline)
        val (videos, fromQuote, textSource) = if (mainVideos.isNotEmpty()) {
            Triple(mainVideos, false, tweet)
        } else {
            val quote = tweet.optJSONObject("quote")
            val quoteVideos = quote?.let { extractFxtwitterVideos(it, deadline) }.orEmpty()
            if (quoteVideos.isNotEmpty()) {
                Triple(quoteVideos, true, quote ?: tweet)
            } else {
                return FxtOutcome.NoVideo
            }
        }

        val author = tweet.optJSONObject("author") ?: textSource.optJSONObject("author")
        val mainText = tweet.optString("text", "").trim()
        val displayText = mainText.ifBlank { textSource.optString("text", "").trim() }.take(120)
        return FxtOutcome.Found(
            ResolveResult.Success(
                authorName = author?.optString("name")?.ifBlank { "未知用户" } ?: "未知用户",
                handle = author?.optString("screen_name") ?: "",
                text = displayText,
                videos = videos,
                fromQuote = fromQuote,
            )
        )
    }

    private fun extractFxtwitterVideos(tweetObj: JSONObject, deadline: Long): List<ResolvedVideo> {
        val media = tweetObj.optJSONObject("media") ?: return emptyList()
        val videos = media.optJSONArray("videos") ?: return emptyList()
        val out = ArrayList<ResolvedVideo>(videos.length())
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val variants = v.optJSONArray("variants")
            val parsedQualities = if (variants != null && variants.length() > 0) {
                parseVariants(variants, deadline)
            } else {
                emptyList()
            }
            val qualities = if (parsedQualities.isNotEmpty()) {
                parsedQualities
            } else {
                val videoUrl = v.optString("url")
                if (videoUrl.isBlank()) continue
                val isHls = isHlsUrl(videoUrl)
                if (isHls) {
                    parseHlsVariants(videoUrl, deadline)
                } else {
                    val w = v.optInt("width", 0)
                    val h = v.optInt("height", 0)
                    listOf(
                        QualityOption(
                            label = qualityLabel(videoUrl, 0),
                            width = w,
                            height = h,
                            bitrateKbps = 0,
                            url = videoUrl,
                            isHls = false,
                        )
                    )
                }
            }
            val posterUrl = v.optString("thumbnail_url").takeIf { it.isNotBlank() }
                ?: media.optString("thumbnail_url").takeIf { it.isNotBlank() }
            val durationMs = (v.optDouble("duration", 0.0) * 1000).toLong().takeIf { it > 0 }
            out.add(
                ResolvedVideo(
                    index = out.size,
                    posterUrl = posterUrl,
                    durationMs = durationMs,
                    qualities = qualities,
                )
            )
        }
        return out
    }

    /** 安全读取响应体：避免某些代理返回的 chunked/gzip 流读不到 EOF 时无限阻塞 */
    private fun safeRead(body: ResponseBody): String = try {
        val src = body.source()
        // 最多读 8MB，到上限即停止，防止异常超大响应拖死
        val buf = okio.Buffer()
        val limit = 8L * 1024 * 1024
        var total = 0L
        while (true) {
            val read = src.read(buf, 8192)
            if (read == -1L) break
            total += read
            if (total >= limit) break
        }
        buf.readUtf8()
    } catch (e: Exception) {
        ""
    }

    private fun parseVariants(variants: JSONArray, deadline: Long): List<QualityOption> {
        val list = ArrayList<QualityOption>(variants.length() * 2)
        val seen = HashSet<String>()
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            // 兼容新旧两种字段命名：新接口 type/src，旧接口 content_type/url
            val type = v.optString("type", v.optString("content_type"))
            val url = v.optString("src", v.optString("url"))
            if (url.isBlank() || !seen.add(url)) continue
            when (type) {
                "video/mp4" -> {
                    val bitrate = v.optInt("bitrate", 0)
                    val dims = parseDims(url)
                    list.add(
                        QualityOption(
                            label = qualityLabel(url, bitrate),
                            width = dims?.first ?: 0,
                            height = dims?.second ?: 0,
                            bitrateKbps = bitrate / 1000,
                            url = url,
                        )
                    )
                }
                // HLS 流：长视频（如 7 分钟）X 只提供 m3u8 分片流，需分片下载后合成。
                // 直接下载 m3u8 当单文件会得到「只播前面一段」的损坏文件。
                "application/x-mpegURL" -> list.addAll(parseHlsVariants(url, deadline))
            }
        }
        return dedupeAndSortQualities(list)
    }

    /**
     * 同分辨率去重并排序：
     * - 同一分辨率（width x height 相同）同时有 MP4 和 HLS 时，只保留 MP4（直链更稳、无合成开销）；
     * - HLS 独有的分辨率（如长视频无 MP4，或 MP4 最高 720p 而 HLS 有 1080p）正常保留；
     * - 若已有 MP4 选项，隐藏解析超时兜底出来的未知分辨率（0x0）通用「HLS 流」选项；
     * - 按分辨率（宽高积）降序，同像素下 MP4 优先，再按码率降序。
     */
    internal fun dedupeAndSortQualities(options: List<QualityOption>): List<QualityOption> {
        val hasMp4 = options.any { !it.isHls }
        val mp4Dims = options
            .filter { !it.isHls && it.width > 0 && it.height > 0 }
            .mapTo(HashSet()) { it.width to it.height }

        return options
            .filter { q ->
                if (!q.isHls) return@filter true
                if (q.width > 0 && q.height > 0) {
                    (q.width to q.height) !in mp4Dims
                } else {
                    !hasMp4
                }
            }
            .sortedWith(
                compareByDescending<QualityOption> { it.width * it.height }
                    .thenBy { it.isHls }
                    .thenByDescending { it.bitrateKbps }
            )
    }

    /**
     * 解析 HLS 主播放列表，为其中每个清晰度生成一项（带 isHls=true）。
     * B01：同时解析 #EXT-X-MEDIA 音频播放列表，把音频轨 URL 挂到每个清晰度选项上，
     * 否则 HlsDownloader 只下载视频轨 → 下载出的视频没有声音。
     * 解析失败则兜底返回单个「HLS 流」选项（master 本身含音频引用），保证仍可下载。
     */
    private fun parseHlsVariants(masterUrl: String, deadline: Long): List<QualityOption> {
        // B16：剩余解析预算不足时不发请求，直接兜底（HlsDownloader 拿 master 也能正确处理音频）
        if (System.currentTimeMillis() >= deadline - 800) return fallbackHlsOption(masterUrl)
        val body = runCatching {
            val req = Request.Builder().url(masterUrl)
                .header("User-Agent", UA)
                .build()
            // callTimeout(4s) 硬限制，阻塞 execute() 也会被掐断；失败兜底为单个「HLS 流」选项
            hlsClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else resp.body?.let { safeRead(it) }
            }
        }.getOrNull()
        return body?.let { parseMasterPlaylist(it, masterUrl) } ?: fallbackHlsOption(masterUrl)
    }

    private fun fallbackHlsOption(masterUrl: String): List<QualityOption> =
        listOf(
            QualityOption(
                label = "HLS 流",
                width = 0, height = 0, bitrateKbps = 0,
                url = masterUrl, isHls = true,
            )
        )

    /**
     * 解析 HLS 主播放列表（含 #EXT-X-STREAM-INF），返回各清晰度选项（每个都带音频轨 URL）；
     * 若已是媒体播放列表则回退单选项。
     */
    fun parseMasterPlaylist(body: String, masterUrl: String): List<QualityOption> {
        val lines = body.split("\n").map { it.trim() }
        if (!lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            // 已是媒体播放列表：取一个通用 HLS 选项
            val dims = Regex("""(\d{3,4})x(\d{3,4})""").find(masterUrl)?.groupValues
            val (w, h) = if (dims != null) dims[1].toInt() to dims[2].toInt() else 0 to 0
            return listOf(
                QualityOption(
                    label = if (w > 0) "${tierLabel(w, h)} · ${w}x${h} · HLS" else "HLS 流",
                    width = w, height = h, bitrateKbps = 0,
                    url = masterUrl, isHls = true,
                )
            )
        }
        // B01：收集音频播放列表（#EXT-X-MEDIA:TYPE=AUDIO），选最高码率那条挂给每个清晰度
        val audioUrls = ArrayList<String>()
        val out = ArrayList<QualityOption>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-MEDIA") && line.contains("TYPE=AUDIO", ignoreCase = true)) {
                Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                    ?.let { audioUrls.add(resolveUri(masterUrl, it)) }
            } else if (line.startsWith("#EXT-X-STREAM-INF")) {
                val res = Regex("""RESOLUTION=(\d{3,4})x(\d{3,4})""").find(line)
                val bw = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                // URI 可能在下一行（绝对或相对）
                var uri: String? = null
                var j = i + 1
                while (j < lines.size && uri == null) {
                    val n = lines[j]
                    if (n.startsWith("#")) { i = j; break }
                    uri = n; i = j
                    j++
                }
                if (uri != null && res != null) {
                    val w = res.groupValues[1].toInt()
                    val h = res.groupValues[2].toInt()
                    out.add(
                        QualityOption(
                            label = "${tierLabel(w, h)} · ${w}x${h} · HLS",
                            width = w, height = h, bitrateKbps = bw / 1000,
                            url = resolveUri(masterUrl, uri), isHls = true,
                        )
                    )
                }
            }
            i++
        }
        val audio = bestAudioPlaylist(audioUrls)
        return out.ifEmpty {
            listOf(QualityOption("HLS 流", 0, 0, 0, masterUrl, isHls = true))
        }.map { it.copy(audioUrl = audio) }
    }

    /** 选最高码率的音频播放列表（URL 里的 audio-<数字> 越大码率越高） */
    fun bestAudioPlaylist(audioUrls: List<String>): String? =
        audioUrls.maxByOrNull { url ->
            Regex("""audio-(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }

    /** m3u8 判定要剥掉查询参数/锚点（B23：带 ?tag= 的 m3u8 会被误当 MP4） */
    fun isHlsUrl(url: String): Boolean =
        url.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

    private fun tierLabel(w: Int, h: Int): String = when (minOf(w, h)) {
        in 1440..Int.MAX_VALUE -> "1440p"
        in 1080..1439 -> "1080p"
        in 720..1079 -> "720p"
        in 480..719 -> "480p"
        in 320..479 -> "360p"
        else -> "240p"
    }

    /** 将播放列表中的相对/根相对 URI 解析为绝对 URL */
    fun resolveUri(base: String, uri: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        if (uri.startsWith("/")) {
            val m = Regex("""(https?://[^/]+)""").find(base)
            return (m?.groupValues?.get(1) ?: "") + uri
        }
        val slash = base.lastIndexOf('/')
        return if (slash >= 0) base.substring(0, slash + 1) + uri else uri
    }


    /**
     * 从 URL 提取宽高，兼容两种路径格式：
     *   旧：.../vid/480x270/xxx.mp4
     *   新：.../vid/avc1/320x568/xxx.mp4   （2026 起多了一层编码器目录）
     */
    private fun parseDims(url: String): Pair<Int, Int>? {
        val dims = Regex("""/(\d{3,4})x(\d{3,4})/""").find(url) ?: return null
        return dims.groupValues[1].toInt() to dims.groupValues[2].toInt()
    }

    /** 从 URL 提取分辨率，如 vid/avc1/1080x1920/ → "1080p"；无分辨率时退回码率 */
    fun qualityLabel(url: String, bitrate: Int): String {
        val dims = parseDims(url)
        if (dims != null) {
            val w = dims.first
            val h = dims.second
            // 短边定档：横屏 1280x720 → 720p；竖屏 720x1280 → 720p
            val p = when (minOf(w, h)) {
                in 1440..Int.MAX_VALUE -> "1440p"
                in 1080..1439 -> "1080p"
                in 720..1079 -> "720p"
                in 480..719 -> "480p"
                in 320..479 -> "360p"
                else -> "240p"
            }
            return "$p · ${w}x${h}"
        }
        return if (bitrate > 0) "${bitrate / 1000}kbps" else "视频"
    }
}
