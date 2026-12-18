package com.xdo.app.net

import com.xdo.app.data.RecordDao
import com.xdo.app.data.RecordStatus
import com.xdo.app.data.VariantsJson
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 内存解析缓存：保存一条推文的完整多视频解析结果（供解析页展示全部视频，无需把未选视频写入数据库）。
 * 最多保留最近 50 条；应用重启后缓存为空时，解析页会自动静默补拉一次。
 */
object TweetResolveCache {
    private const val MAX_SIZE = 50
    private val map = object : LinkedHashMap<String, ResolveResult.Success>(MAX_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolveResult.Success>?): Boolean =
            size > MAX_SIZE
    }

    private val _updates = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val updates: SharedFlow<String> = _updates.asSharedFlow()

    fun get(tweetId: String): ResolveResult.Success? = synchronized(map) { map[tweetId] }

    fun put(tweetId: String, result: ResolveResult.Success) {
        synchronized(map) { map[tweetId] = result }
        _updates.tryEmit(tweetId)
    }
}

/**
 * 统一的解析入口：解析结果安全写回数据库。
 *
 * 修复的问题：
 * - B02：resolve 不再用旧快照整行 REPLACE（否则重复分享会把 DONE 打回 READY）；
 * - B03：resolveAgain 之前只改状态不解析，现统一走真实解析；
 * - B12：删除记录后在途解析会把记录「复活」——写回用条件 UPDATE，
 *         记录已被删除时 UPDATE 影响行数为 0，自然放弃；
 * - 写回只更新元数据字段，绝不触碰 chosenUrl/fileUri/progress/fileSize/positionMs。
 */
object RecordResolver {

    /** 允许发起解析/被解析结果覆盖的状态 */
    val RESOLVABLE = listOf(RecordStatus.PARSING, RecordStatus.READY, RecordStatus.FAILED)

    /**
     * 对指定记录执行解析并写回。记录不存在或状态不允许（DONE/DOWNLOADING/PAUSED）时直接返回。
     */
    suspend fun resolveAndApply(dao: RecordDao, recordId: Long): ResolveResult {
        val rec = dao.getById(recordId) ?: return ResolveResult.Failure("记录不存在")
        if (rec.status !in RESOLVABLE) {
            return ResolveResult.Failure("当前状态无需解析")
        }
        dao.updateStatusIn(recordId, RecordStatus.PARSING, null, RESOLVABLE)
        val result = XResolver.resolve(rec.tweetId)
        when (result) {
            is ResolveResult.Success -> {
                TweetResolveCache.put(rec.tweetId, result)
                val video = result.videos.getOrNull(rec.videoIndex) ?: result.videos.first()
                dao.applyResolveResult(
                    id = recordId,
                    authorName = result.authorName,
                    handle = result.handle,
                    text = result.text,
                    posterUrl = video.posterUrl,
                    durationMs = video.durationMs,
                    variantsJson = VariantsJson.encode(video.qualities),
                    videoCount = result.videos.size,
                    status = RecordStatus.READY,
                    errorMsg = null,
                    allowed = RESOLVABLE,
                )
            }
            is ResolveResult.Failure -> {
                dao.updateStatusIn(recordId, RecordStatus.FAILED, result.message, RESOLVABLE)
            }
        }
        return result
    }

    /** 仅解析并写入内存缓存，不改动数据库记录（用于冷启动后多视频解析页补全视频列表） */
    suspend fun resolveToCache(tweetId: String): ResolveResult {
        val result = XResolver.resolve(tweetId)
        if (result is ResolveResult.Success) {
            TweetResolveCache.put(tweetId, result)
        }
        return result
    }
}
