package com.xdo.app

import com.xdo.app.data.QualityOption
import com.xdo.app.net.XResolver
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多视频与引用推文解析逻辑测试（Syndication + FxTwitter） */
class XResolverMultiVideoTest {

    private val deadline = System.currentTimeMillis() + 10_000L

    @Test
    fun `syndication extracts all videos from mediaDetails and skips photos`() {
        val json = JSONObject(
            """
            {
              "__typename": "Tweet",
              "text": "两条视频加一张图",
              "user": { "name": "Alice", "screen_name": "alice" },
              "mediaDetails": [
                {
                  "type": "photo",
                  "media_url_https": "https://pbs.twimg.com/media/photo1.jpg"
                },
                {
                  "type": "video",
                  "media_url_https": "https://pbs.twimg.com/thumb1.jpg",
                  "video_info": {
                    "duration_millis": 12000,
                    "variants": [
                      { "content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/vid/640x360/v1_low.mp4" },
                      { "content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/vid/1280x720/v1_hd.mp4" }
                    ]
                  }
                },
                {
                  "type": "animated_gif",
                  "media_url_https": "https://pbs.twimg.com/thumb2.jpg",
                  "video_info": {
                    "duration_millis": 5000,
                    "variants": [
                      { "content_type": "video/mp4", "bitrate": 0, "url": "https://video.twimg.com/tweet_video/gif2.mp4" }
                    ]
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val res = XResolver.parseSyndicationJson(json, deadline)
        assertTrue(res is XResolver.PrimaryResult.Ok)
        val ok = (res as XResolver.PrimaryResult.Ok).r
        assertFalse(ok.fromQuote)
        assertEquals(2, ok.videos.size)

        assertEquals(0, ok.videos[0].index)
        assertEquals("https://pbs.twimg.com/thumb1.jpg", ok.videos[0].posterUrl)
        assertEquals(12000L, ok.videos[0].durationMs)
        assertEquals(2, ok.videos[0].qualities.size)
        // 按分辨率降序：第 0 项为最高清
        assertTrue(ok.videos[0].qualities[0].url.contains("1280x720"))

        assertEquals(1, ok.videos[1].index)
        assertEquals("https://pbs.twimg.com/thumb2.jpg", ok.videos[1].posterUrl)
        assertEquals(5000L, ok.videos[1].durationMs)
        assertEquals(1, ok.videos[1].qualities.size)
    }

    @Test
    fun `syndication falls back to quoted_tweet when main tweet has no video`() {
        val json = JSONObject(
            """
            {
              "__typename": "Tweet",
              "text": "转发评论一下",
              "user": { "name": "Bob", "screen_name": "bob" },
              "quoted_tweet": {
                "text": "原推文",
                "user": { "name": "Origin", "screen_name": "origin" },
                "mediaDetails": [
                  {
                    "type": "video",
                    "media_url_https": "https://pbs.twimg.com/q1.jpg",
                    "video_info": {
                      "duration_millis": 9000,
                      "variants": [
                        { "content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/vid/1280x720/q1.mp4" }
                      ]
                    }
                  },
                  {
                    "type": "video",
                    "media_url_https": "https://pbs.twimg.com/q2.jpg",
                    "video_info": {
                      "duration_millis": 18000,
                      "variants": [
                        { "content_type": "video/mp4", "bitrate": 5000000, "url": "https://video.twimg.com/vid/1920x1080/q2.mp4" }
                      ]
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val res = XResolver.parseSyndicationJson(json, deadline)
        assertTrue(res is XResolver.PrimaryResult.Ok)
        val ok = (res as XResolver.PrimaryResult.Ok).r
        assertTrue(ok.fromQuote)
        assertEquals("转发评论一下", ok.text)
        assertEquals(2, ok.videos.size)
        assertTrue(ok.videos[1].qualities[0].url.contains("1920x1080"))
    }

    @Test
    fun `fxtwitter extracts all videos with variants`() {
        val json = JSONObject(
            """
            {
              "code": 200,
              "tweet": {
                "text": "fx multi",
                "author": { "name": "Carol", "screen_name": "carol" },
                "media": {
                  "videos": [
                    {
                      "url": "https://video.twimg.com/vid/1280x720/a.mp4",
                      "thumbnail_url": "https://pbs.twimg.com/a.jpg",
                      "duration": 10.5,
                      "variants": [
                        { "content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/vid/640x360/a.mp4" },
                        { "content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/vid/1280x720/a.mp4" }
                      ]
                    },
                    {
                      "url": "https://video.twimg.com/vid/1920x1080/b.mp4",
                      "thumbnail_url": "https://pbs.twimg.com/b.jpg",
                      "duration": 20.0,
                      "width": 1920,
                      "height": 1080
                    }
                  ]
                }
              }
            }
            """.trimIndent()
        )
        val res = XResolver.parseFxtwitterJson(json, deadline)
        assertTrue(res is XResolver.FxtOutcome.Found)
        val ok = (res as XResolver.FxtOutcome.Found).r
        assertFalse(ok.fromQuote)
        assertEquals(2, ok.videos.size)
        assertEquals(2, ok.videos[0].qualities.size)
        assertTrue(ok.videos[0].qualities[0].url.contains("1280x720"))
        assertEquals(10500L, ok.videos[0].durationMs)
        assertEquals(1, ok.videos[1].qualities.size)
        assertTrue(ok.videos[1].qualities[0].url.contains("1920x1080"))
    }

    @Test
    fun `fxtwitter falls back to quote tweet video`() {
        val json = JSONObject(
            """
            {
              "code": 200,
              "tweet": {
                "text": "看原视频",
                "author": { "name": "Dave", "screen_name": "dave" },
                "quote": {
                  "text": "原内容",
                  "author": { "name": "Orig", "screen_name": "orig" },
                  "media": {
                    "videos": [
                      {
                        "url": "https://video.twimg.com/vid/1280x720/quoted.mp4",
                        "thumbnail_url": "https://pbs.twimg.com/quoted.jpg",
                        "duration": 7.0
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent()
        )
        val res = XResolver.parseFxtwitterJson(json, deadline)
        assertTrue(res is XResolver.FxtOutcome.Found)
        val ok = (res as XResolver.FxtOutcome.Found).r
        assertTrue(ok.fromQuote)
        assertEquals(1, ok.videos.size)
        assertEquals("https://video.twimg.com/vid/1280x720/quoted.mp4", ok.videos[0].qualities[0].url)
    }

    @Test
    fun `dedupeAndSortQualities keeps MP4 over same-resolution HLS but retains HLS-only higher tier`() {
        val input = listOf(
            QualityOption("720p · 1280x720 · HLS", 1280, 720, 2500, "https://v/720.m3u8", isHls = true),
            QualityOption("720p · 1280x720", 1280, 720, 0, "https://v/720.mp4", isHls = false),
            QualityOption("1080p · 1920x1080 · HLS", 1920, 1080, 5000, "https://v/1080.m3u8", isHls = true),
            QualityOption("360p · 640x360", 640, 360, 800, "https://v/360.mp4", isHls = false),
            QualityOption("360p · 640x360 · HLS", 640, 360, 900, "https://v/360.m3u8", isHls = true),
            QualityOption("HLS 流", 0, 0, 0, "https://v/master.m3u8", isHls = true),
        )
        val out = XResolver.dedupeAndSortQualities(input)
        assertEquals(3, out.size)
        // 1080p 只有 HLS → 保留
        assertEquals("https://v/1080.m3u8", out[0].url)
        assertTrue(out[0].isHls)
        // 720p 和 360p 同分辨率都有 MP4 → 只保留 MP4
        assertEquals("https://v/720.mp4", out[1].url)
        assertFalse(out[1].isHls)
        assertEquals("https://v/360.mp4", out[2].url)
        assertFalse(out[2].isHls)
    }

    @Test
    fun `dedupeAndSortQualities keeps HLS fallback when no MP4 exists`() {
        val input = listOf(
            QualityOption("HLS 流", 0, 0, 0, "https://v/master.m3u8", isHls = true),
        )
        val out = XResolver.dedupeAndSortQualities(input)
        assertEquals(1, out.size)
        assertTrue(out[0].isHls)
    }
}
