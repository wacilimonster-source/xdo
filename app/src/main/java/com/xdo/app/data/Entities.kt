package com.xdo.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object RecordStatus {
    const val PARSING = 0
    const val READY = 1
    const val DOWNLOADING = 2
    const val PAUSED = 3
    const val DONE = 4
    const val FAILED = 5
}

data class QualityOption(
    val label: String,
    val width: Int,
    val height: Int,
    val bitrateKbps: Int,
    val url: String,
    /** true 表示 url 为 HLS(m3u8) 播放列表，需分片下载后合成 */
    val isHls: Boolean = false,
    /** HLS 音频播放列表 URL（X 的 HLS 音视频分离；为空表示由下载器从 master 自行解析） */
    val audioUrl: String? = null,
)

/**
 * D-01（DB v2）/ 多视频（DB v3）索引：
 * - (tweetId, videoIndex) 唯一：同一推文的第 N 个视频只有一条记录，并发分享也不会插出重复行；
 * - status：启动对账按状态查；createdAt：首页按时间倒序。
 * 改动这里的索引必须同步写迁移（见 Migrations.kt），索引名用 Room 默认名。
 */
@Entity(
    tableName = "records",
    indices = [
        Index(value = ["tweetId", "videoIndex"], unique = true),
        Index(value = ["status"]),
        Index(value = ["createdAt"]),
    ],
)
data class DownloadRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceUrl: String,
    val tweetId: String,
    /** 该记录对应推文内的第几个视频（0 起）；单视频推文恒为 0 */
    @ColumnInfo(defaultValue = "0")
    val videoIndex: Int = 0,
    /** 该推文包含的视频总数；单视频推文恒为 1 */
    @ColumnInfo(defaultValue = "1")
    val videoCount: Int = 1,
    val authorName: String,
    val handle: String,
    val text: String,
    val posterUrl: String?,
    val durationMs: Long?,
    val variantsJson: String,
    val chosenLabel: String?,
    val chosenUrl: String?,
    val status: Int,
    val progress: Int,
    val fileUri: String?,
    val fileSize: Long?,
    val errorMsg: String?,
    val positionMs: Long,
    val createdAt: Long,
    val completedAt: Long?,
)