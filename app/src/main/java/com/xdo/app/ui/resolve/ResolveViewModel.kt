package com.xdo.app.ui.resolve

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.xdo.app.XDoApp
import com.xdo.app.data.DownloadRecord
import com.xdo.app.data.QualityOption
import com.xdo.app.data.RecordStatus
import com.xdo.app.data.VariantsJson
import com.xdo.app.dl.AppPrefsHolder
import com.xdo.app.net.RecordResolver
import com.xdo.app.net.ResolveResult
import com.xdo.app.net.ResolvedVideo
import com.xdo.app.net.TweetResolveCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 解析页 VM（支持单视频与多视频推文、引用推文视频）。
 *
 * - 单视频推文：表现与原版一致，直接展示封面 + 清晰度列表 + 下载按钮；
 * - 多视频推文（方案 A）：顶部展示全部视频缩略图切换条，按需单下或「全部下载（最高清）」，
 *   只保留用户实际下载的视频记录在首页列表。
 */
class ResolveViewModel(app: Application) : AndroidViewModel(app) {

    private val dao = (app as XDoApp).db.recordDao()
    private val prefs = AppPrefsHolder.get(app)

    private val _record = MutableStateFlow<DownloadRecord?>(null)
    val record: StateFlow<DownloadRecord?> = _record.asStateFlow()

    /** 同一推文下所有已入库视频记录（videoIndex -> DownloadRecord） */
    private val _siblingRecords = MutableStateFlow<Map<Int, DownloadRecord>>(emptyMap())
    val siblingRecords: StateFlow<Map<Int, DownloadRecord>> = _siblingRecords.asStateFlow()

    /** 当前推文解析出的全部视频 */
    private val _videos = MutableStateFlow<List<ResolvedVideo>>(emptyList())
    val videos: StateFlow<List<ResolvedVideo>> = _videos.asStateFlow()

    /** 是否来自引用推文 */
    private val _fromQuote = MutableStateFlow(false)
    val fromQuote: StateFlow<Boolean> = _fromQuote.asStateFlow()

    /** 当前选中的视频序号（对应 _videos 索引） */
    private val _activeVideoIndex = MutableStateFlow(0)
    val activeVideoIndex: StateFlow<Int> = _activeVideoIndex.asStateFlow()

    /** 当前选中视频的清晰度列表 */
    private val _qualities = MutableStateFlow<List<QualityOption>>(emptyList())
    val qualities: StateFlow<List<QualityOption>> = _qualities.asStateFlow()

    /** 当前选中视频所选清晰度索引 */
    private val _selectedIndex = MutableStateFlow(0)
    val selectedIndex: StateFlow<Int> = _selectedIndex.asStateFlow()

    /** 当前选中视频是否正在下载 */
    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    /** 冷启动后多视频列表正在后台补拉时为 true */
    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var watchJob: Job? = null
    private var siblingWatchJob: Job? = null
    private var cacheWatchJob: Job? = null

    /** 记录每个视频用户手动选过的清晰度索引，切来切去不丢选择 */
    private val manualQualityByVideo = HashMap<Int, Int>()

    /** 是否已初始化过初始选中的视频序号 */
    private var initializedActiveVideo = false

    /** 记录初始占位记录 ID（用于按需入库：用户只下其他视频时清理未下载的 READY 占位） */
    private var initialRecordId: Long = -1L
    private var currentTweetId: String? = null
    private var coldFetchTriggered = false

    /** R6：同一条记录只允许一个「重新解析」在跑，连点不会并发多次请求 */
    private val resolvingIds = HashSet<Long>()

    fun consumeMessage() {
        _message.value = null
    }

    fun load(recordId: Long) {
        if (watchJob?.isActive == true) return
        initialRecordId = recordId
        watchJob = viewModelScope.launch {
            dao.observeById(recordId).collectLatest { rec ->
                if (rec != null) {
                    _record.value = rec
                    ensureTweetWatchers(rec.tweetId)
                    syncVideosAndSelection(rec)
                } else if (_record.value == null) {
                    // 从未加载到任何记录，确实不存在
                    _record.value = null
                }
                // 注意：若初始 READY 占位记录被按需清理，_record 保留已有快照或由 siblingWatchJob 接管，不闪「记录不存在」
            }
        }
    }

    private fun ensureTweetWatchers(tweetId: String) {
        if (currentTweetId == tweetId) return
        currentTweetId = tweetId
        siblingWatchJob?.cancel()
        siblingWatchJob = viewModelScope.launch {
            dao.observeByTweetId(tweetId).collectLatest { list ->
                val map = list.associateBy { it.videoIndex }
                _siblingRecords.value = map
                // 若初始占位行已被删掉，用同推文现存记录兜底 _record
                if (list.isNotEmpty() && _record.value?.let { cur -> list.none { it.id == cur.id } } == true) {
                    _record.value = list.first()
                }
                refreshActiveVideoState()
            }
        }
        cacheWatchJob?.cancel()
        cacheWatchJob = viewModelScope.launch {
            TweetResolveCache.updates.collect { updatedTweetId ->
                if (updatedTweetId == tweetId) {
                    _record.value?.let { syncVideosAndSelection(it) }
                }
            }
        }
    }

    private fun syncVideosAndSelection(rec: DownloadRecord) {
        val cached = TweetResolveCache.get(rec.tweetId)
        if (cached != null && cached.videos.isNotEmpty()) {
            _fromQuote.value = cached.fromQuote
            _videos.value = cached.videos
        } else {
            val qs = VariantsJson.decode(rec.variantsJson)
            if (qs.isNotEmpty()) {
                _videos.value = listOf(
                    ResolvedVideo(
                        index = rec.videoIndex,
                        posterUrl = rec.posterUrl,
                        durationMs = rec.durationMs,
                        qualities = qs,
                    )
                )
            } else {
                _videos.value = emptyList()
            }
            // 冷启动后缓存为空且已知是多视频推文 → 静默补拉完整视频列表（不改数据库状态）
            if (rec.videoCount > 1 && !coldFetchTriggered && rec.status != RecordStatus.PARSING) {
                coldFetchTriggered = true
                fetchFullListToCache(rec.tweetId)
            }
        }

        val list = _videos.value
        if (!initializedActiveVideo && list.isNotEmpty()) {
            initializedActiveVideo = true
            val siblings = _siblingRecords.value
            val targetIdx = when {
                // 如果从已完成的记录点进来且还有其他未下载的视频，自动切到第一个未下载的视频
                list.size > 1 && siblings[rec.videoIndex]?.status == RecordStatus.DONE -> {
                    list.indexOfFirst { siblings[it.index]?.status != RecordStatus.DONE }
                        .takeIf { it >= 0 } ?: 0
                }
                else -> list.indexOfFirst { it.index == rec.videoIndex }.takeIf { it >= 0 } ?: 0
            }
            _activeVideoIndex.value = targetIdx
        } else if (list.isNotEmpty() && _activeVideoIndex.value !in list.indices) {
            _activeVideoIndex.value = 0
        }
        refreshActiveVideoState()
    }

    private fun fetchFullListToCache(tweetId: String) {
        viewModelScope.launch {
            _loadingMore.value = true
            try {
                RecordResolver.resolveToCache(tweetId)
            } finally {
                _loadingMore.value = false
            }
        }
    }

    private fun refreshActiveVideoState() {
        val list = _videos.value
        val activeIdx = _activeVideoIndex.value
        val video = list.getOrNull(activeIdx)
        val qs = video?.qualities ?: emptyList()
        _qualities.value = qs
        if (video == null) {
            _downloading.value = false
            return
        }
        val sibling = _siblingRecords.value[video.index]
        _downloading.value = sibling?.status == RecordStatus.DOWNLOADING
        val manual = manualQualityByVideo[video.index]
        val chosenIdx = sibling?.chosenLabel?.let { label ->
            qs.indexOfFirst { it.label == label }
        }
        _selectedIndex.value = when {
            manual != null && manual in qs.indices -> manual
            chosenIdx != null && chosenIdx in qs.indices -> chosenIdx
            else -> defaultIndexFor(qs)
        }
    }

    fun selectVideo(listIndex: Int) {
        if (listIndex !in _videos.value.indices) return
        _activeVideoIndex.value = listIndex
        refreshActiveVideoState()
    }

    fun select(index: Int) {
        if (index !in _qualities.value.indices) return
        _selectedIndex.value = index
        _videos.value.getOrNull(_activeVideoIndex.value)?.let { v ->
            manualQualityByVideo[v.index] = index
        }
    }

    /** 待下载视频数量（排除已下载与下载中），供「全部下载」按钮显示 */
    fun remainingDownloadCount(): Int {
        val siblings = _siblingRecords.value
        return _videos.value.count { v ->
            val st = siblings[v.index]?.status
            st != RecordStatus.DONE && st != RecordStatus.DOWNLOADING
        }
    }

    /** 预估「全部下载（最高清）」总大小（能估算出的视频之和） */
    fun estimatedAllBytes(): Long? {
        val siblings = _siblingRecords.value
        var sum = 0L
        var any = false
        for (v in _videos.value) {
            val st = siblings[v.index]?.status
            if (st == RecordStatus.DONE || st == RecordStatus.DOWNLOADING) continue
            val best = v.qualities.firstOrNull() ?: continue
            val dur = v.durationMs ?: continue
            if (best.bitrateKbps > 0 && dur > 0) {
                sum += best.bitrateKbps.toLong() * dur / 8
                any = true
            }
        }
        return if (any && sum > 0) sum else null
    }

    /** 下载当前选中的视频；force=true 用于移动网络下强制下载 */
    fun startDownload(force: Boolean = false, onDone: () -> Unit) {
        val rec = _record.value ?: return
        val list = _videos.value
        val video = list.getOrNull(_activeVideoIndex.value)
        val qs = _qualities.value
        val idx = _selectedIndex.value
        if (video == null || qs.isEmpty() || idx !in qs.indices) {
            _message.value = "暂无可下载的视频源"
            return
        }
        val existingSibling = _siblingRecords.value[video.index]
        if (existingSibling?.status == RecordStatus.DOWNLOADING) {
            _message.value = "该视频正在下载中"
            return
        }
        val chosen = qs[idx]
        val cached = TweetResolveCache.get(rec.tweetId)
        val totalVideos = maxOf(list.size, rec.videoCount)

        viewModelScope.launch {
            val startedId = ensureAndStartVideo(
                tweetId = rec.tweetId,
                sourceUrl = rec.sourceUrl,
                authorName = cached?.authorName ?: rec.authorName,
                handle = cached?.handle ?: rec.handle,
                text = cached?.text ?: rec.text,
                videoCount = totalVideos,
                video = video,
                chosen = chosen,
                force = force,
            )
            if (startedId <= 0) {
                _message.value = "创建下载任务失败，请重试"
                return@launch
            }
            // 方案 A 按需入库：若用户只下载了其他视频，清理初始未下载的 READY 占位记录
            if (totalVideos > 1 && initialRecordId > 0 && initialRecordId != startedId) {
                val initRec = dao.getById(initialRecordId)
                if (initRec != null && initRec.status == RecordStatus.READY && initRec.chosenUrl == null) {
                    dao.deleteById(initRec.id)
                }
            }
            if (totalVideos <= 1) {
                onDone()
            } else {
                // 检查是否还有其他未下载的视频；全部已开始/已完成则直接回首页
                val nowSiblings = dao.findAllByTweetId(rec.tweetId).associateBy { it.videoIndex }
                val remaining = list.count { v ->
                    val st = nowSiblings[v.index]?.status
                    st != RecordStatus.DONE && st != RecordStatus.DOWNLOADING
                }
                if (remaining == 0) {
                    onDone()
                } else {
                    _message.value = "已开始下载视频 ${video.index + 1}/$totalVideos"
                }
            }
        }
    }

    /** 一键全部下载（跳过已完成/下载中，每个视频默认取最高清） */
    fun startDownloadAll(force: Boolean = false, onDone: () -> Unit) {
        val rec = _record.value ?: return
        val list = _videos.value
        if (list.isEmpty()) {
            _message.value = "暂无可下载的视频源"
            return
        }
        val cached = TweetResolveCache.get(rec.tweetId)
        val totalVideos = maxOf(list.size, rec.videoCount)

        viewModelScope.launch {
            val siblings = dao.findAllByTweetId(rec.tweetId).associateBy { it.videoIndex }
            var startedCount = 0
            for (video in list) {
                val st = siblings[video.index]?.status
                if (st == RecordStatus.DONE || st == RecordStatus.DOWNLOADING) continue
                // 全部下载按「最高清」取第 0 项（qualities 已按分辨率与码率降序排列）
                val best = video.qualities.firstOrNull() ?: continue
                val id = ensureAndStartVideo(
                    tweetId = rec.tweetId,
                    sourceUrl = rec.sourceUrl,
                    authorName = cached?.authorName ?: rec.authorName,
                    handle = cached?.handle ?: rec.handle,
                    text = cached?.text ?: rec.text,
                    videoCount = totalVideos,
                    video = video,
                    chosen = best,
                    force = force,
                )
                if (id > 0) startedCount++
            }
            if (startedCount == 0) {
                _message.value = "全部视频已在下载或已完成"
            } else {
                onDone()
            }
        }
    }

    private suspend fun ensureAndStartVideo(
        tweetId: String,
        sourceUrl: String,
        authorName: String,
        handle: String,
        text: String,
        videoCount: Int,
        video: ResolvedVideo,
        chosen: QualityOption,
        force: Boolean,
    ): Long {
        val existing = dao.findByTweetAndIndex(tweetId, video.index)
        val recordId = if (existing != null) {
            dao.upsert(
                existing.copy(
                    authorName = authorName.ifBlank { existing.authorName },
                    handle = handle.ifBlank { existing.handle },
                    text = text.ifBlank { existing.text },
                    posterUrl = video.posterUrl ?: existing.posterUrl,
                    durationMs = video.durationMs ?: existing.durationMs,
                    variantsJson = VariantsJson.encode(video.qualities),
                    videoCount = videoCount,
                    chosenLabel = chosen.label,
                    chosenUrl = chosen.url,
                    status = RecordStatus.DOWNLOADING,
                    progress = 0,
                    errorMsg = null,
                )
            )
            existing.id
        } else {
            val now = System.currentTimeMillis()
            val newRec = DownloadRecord(
                sourceUrl = sourceUrl,
                tweetId = tweetId,
                videoIndex = video.index,
                videoCount = videoCount,
                authorName = authorName,
                handle = handle,
                text = text,
                posterUrl = video.posterUrl,
                durationMs = video.durationMs,
                variantsJson = VariantsJson.encode(video.qualities),
                chosenLabel = chosen.label,
                chosenUrl = chosen.url,
                status = RecordStatus.DOWNLOADING,
                progress = 0,
                fileUri = null,
                fileSize = null,
                errorMsg = null,
                positionMs = 0,
                createdAt = now + video.index,
                completedAt = null,
            )
            val inserted = dao.insertIfAbsent(newRec)
            if (inserted > 0) inserted
            else dao.findByTweetAndIndex(tweetId, video.index)?.id ?: return -1L
        }
        com.xdo.app.dl.AppHolder.downloadManager?.startDownload(recordId, force)
        return recordId
    }

    /** 重新解析（解析失败时使用）。B03：执行真实解析并写回，DB Flow 会自动刷新 UI */
    fun resolveAgain(recordId: Long) {
        val acquired = synchronized(resolvingIds) { resolvingIds.add(recordId) }
        if (!acquired) return
        viewModelScope.launch {
            try {
                RecordResolver.resolveAndApply(dao, recordId)
            } finally {
                synchronized(resolvingIds) { resolvingIds.remove(recordId) }
                _downloading.value = false
            }
        }
    }

    /**
     * 全局默认清晰度偏好 → 当前列表中的索引。
     * R-01：解析页给匹配默认偏好的清晰度挂「默认」徽章；saved<=0 表示「智能」，取最高清（已降序）。
     */
    fun defaultIndexFor(qs: List<QualityOption>): Int {
        if (qs.isEmpty()) return 0
        val saved = prefs.defaultQualityIndex
        if (saved <= 0) return 0
        val targets = listOf(0, 1440, 1080, 720, 480, 360, 240)
        val target = targets.getOrElse(saved) { 240 }
        var best = 0
        var bestDiff = Int.MAX_VALUE
        qs.forEachIndexed { i, q ->
            val p = Regex("""(\d{3,4})p""").find(q.label)
                ?.groupValues?.get(1)?.toIntOrNull()
            if (p != null) {
                val diff = kotlin.math.abs(p - target)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = i
                }
            }
        }
        return best
    }
}
