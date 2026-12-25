/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit & integration tests for v2 `fs_events` SSE photo notifications,
 * `AutoTransferMode` filtering, and reconnect deduplication.
 */
class PhotoEventStreamTest {

    @Test
    fun daemonCapsParsesFsEventsFlag() {
        val withEvents = DaemonCaps.parse(
            """{"version":2,"daemon":"nx-rc-v2","mjpeg":true,"osd_z":true,"fs_api":true,"fs_events":true,"raw_thumb":true,"lut":true,"time_sync":true}""",
        )
        assertTrue(withEvents.fsEvents)
        assertTrue("SSE" in withEvents.shortFeatureList())

        val withoutEvents = DaemonCaps.parse(
            """{"version":2,"daemon":"nx-rc-v2","mjpeg":true}""",
        )
        assertFalse(withoutEvents.fsEvents)
        assertFalse("SSE" in withoutEvents.shortFeatureList())
    }

    @Test
    fun parseEventsHandlesCommentsMultiplePhotosAndMalformedJson() = runBlocking {
        val raw = buildString {
            append(": connected\n\n")
            append("id: 1\n")
            append("event: photo\n")
            append("""data: {"id":1,"dir":"100PHOTO","name":"SAM_4640.JPG","size":6514896,"mtime":1797662515,"kind":"jpg"}""")
            append("\n\n")
            append(": keepalive\n\n")
            append("id: 2\n")
            append("event: photo\n")
            append("data: not-valid-json\n\n")
            append("id: 3\n")
            append("event: photo\n")
            append("""data: {"id":3,"dir":"100PHOTO","name":"SAM_4640.SRW","size":37543514,"mtime":1797662516,"kind":"srw"}""")
            append("\n\n")
        }

        val comments = mutableListOf<String>()
        val events = mutableListOf<PhotoEvent>()
        PhotoEventStream.parseEvents(
            input = ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)),
            onComment = { comments += it },
            onEvent = { events += it },
        )

        assertEquals(listOf("connected", "keepalive"), comments)
        assertEquals(2, events.size)
        assertEquals(1L, events[0].id)
        assertEquals("100PHOTO/SAM_4640.JPG", events[0].relPath)
        assertTrue(events[0].isJpeg)
        assertEquals(6514896L, events[0].size)

        assertEquals(3L, events[1].id)
        assertEquals("100PHOTO/SAM_4640.SRW", events[1].relPath)
        assertTrue(events[1].isRaw)
        assertEquals(37543514L, events[1].size)
    }

    @Test
    fun streamSendsLastEventIdHeaderAndReceivesEventsOverHttp() = runBlocking {
        var seenLastEventId: String? = null
        var seenAccept: String? = null
        val sseBody = buildString {
            append(": connected\n\n")
            append("id: 2\n")
            append("event: photo\n")
            append("""data: {"id":2,"dir":"100PHOTO","name":"SAM_4641.JPG","size":5239861,"mtime":1797662518,"kind":"jpg"}""")
            append("\n\n")
        }.toByteArray(Charsets.UTF_8)

        val srv = FakeHttpServer { req ->
            if (req.path == "/api/v1/fs/events") {
                seenLastEventId = req.headers["last-event-id"]
                seenAccept = req.headers["accept"]
                FakeHttpServer.Response(
                    code = 200,
                    contentType = "text/event-stream; charset=utf-8",
                    body = sseBody,
                )
            } else {
                FakeHttpServer.Response(code = 404)
            }
        }.start()

        try {
            val cam = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            var connected = false
            val got = mutableListOf<PhotoEvent>()
            cam.streamPhotoEvents(
                lastEventId = 1L,
                onConnected = { connected = true },
                onEvent = { got += it },
            )
            assertTrue(connected)
            assertEquals("1", seenLastEventId)
            assertEquals("text/event-stream", seenAccept)
            assertEquals(1, got.size)
            assertEquals("SAM_4641.JPG", got[0].name)
        } finally {
            srv.stop()
        }
    }

    @Test
    fun streamThrowsUnsupportedOn404() = runBlocking {
        val srv = FakeHttpServer { FakeHttpServer.Response(code = 404) }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            var status = 0
            try {
                cam.streamPhotoEvents { }
            } catch (e: PhotoEventStream.UnsupportedException) {
                status = e.statusCode
            }
            assertEquals(404, status)
        } finally {
            srv.stop()
        }
    }

    @Test
    fun modeFilteringAndDeduplicatorBehavior() {
        val jpg = PhotoEvent(1, "100PHOTO", "SAM_4640.JPG", 6_500_000, 100, "jpg")
        val srw = PhotoEvent(2, "100PHOTO", "SAM_4640.SRW", 37_500_000, 101, "srw")
        val mp4 = PhotoEvent(3, "100PHOTO", "SAM_4642.MP4", 90_000_000, 102, "video")

        assertTrue(AutoTransferMode.JPG_ONLY.matches(jpg))
        assertFalse(AutoTransferMode.JPG_ONLY.matches(srw))
        assertFalse(AutoTransferMode.JPG_ONLY.matches(mp4))

        assertTrue(AutoTransferMode.JPG_AND_RAW.matches(jpg))
        assertTrue(AutoTransferMode.JPG_AND_RAW.matches(srw))
        assertFalse(AutoTransferMode.JPG_AND_RAW.matches(mp4))

        assertTrue(AutoTransferMode.PREVIEW_ONLY.matches(jpg))
        assertTrue(AutoTransferMode.PREVIEW_ONLY.matches(srw))

        // Exact dedup in JPG_AND_RAW allows both JPG and SRW, rejects duplicate replay
        val dedupFull = PhotoEventStream.Deduplicator()
        assertTrue(dedupFull.markIfNew(jpg, AutoTransferMode.JPG_AND_RAW))
        assertTrue(dedupFull.markIfNew(srw, AutoTransferMode.JPG_AND_RAW))
        assertFalse(dedupFull.markIfNew(jpg, AutoTransferMode.JPG_AND_RAW))

        // Stem dedup in PREVIEW_ONLY prevents saving two previews for one JPG+SRW shot
        val dedupPreview = PhotoEventStream.Deduplicator()
        assertTrue(dedupPreview.markIfNew(jpg, AutoTransferMode.PREVIEW_ONLY))
        assertFalse(dedupPreview.markIfNew(srw, AutoTransferMode.PREVIEW_ONLY))
    }
}
