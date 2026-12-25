/*
 * NXConnectForNX500 — 三星 NX500 相机的照片传输与遥控 App
 * Copyright (C) 2026 Katsiy and contributors
 *
 * 本程序是自由软件：你可以依据 GNU Affero 通用公共许可证第 3 版
 * （或任何更新版本）的条款重新分发和/或修改它。
 * 本程序按"有用"的目的分发，但不提供任何担保。
 * 详见随附的 LICENSE 文件，或 <https://www.gnu.org/licenses/>。
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 相机广播报文解析测试。
 *
 * 用到的报文与 JSON 都是**真机抓回来的原文**（NX500 / 1.12 / 192.168.5.39），
 * 不是照着文档编的。
 */
class NxBeaconParserTest {

    /** 真机 `/api/v1/camera/status` 的 cameras 字段原文 */
    private val realStatusJson = """{"battery_charging":false,"battery_percent":-1,""" +
        """"battery_level":3,"drive":"UNKNOWN","mode":"UNKNOWN","hevc":"off",""" +
        """"cameras":[{"ip":"192.168.5.39","packet":"NX_REMOTE|0.9|NX500|1.12|a0:21:95:9f:a1:ab|"}]}"""

    private val realPacket = "NX_REMOTE|0.9|NX500|1.12|a0:21:95:9f:a1:ab|"

    @Test
    fun `解析真机广播报文`() {
        val b = NxBeaconParser.parse("192.168.5.39", realPacket)
        assertEquals("192.168.5.39", b.ip)
        assertEquals("0.9", b.protocolVersion)
        assertEquals("NX500", b.model)
        assertEquals("1.12", b.firmware)
        assertEquals("a0:21:95:9f:a1:ab", b.mac)
    }

    @Test
    fun `报文尾部的 NUL 补齐被清掉`() {
        val raw = ByteArray(64)
        realPacket.toByteArray().copyInto(raw)
        val text = NxBeaconParser.cleanPacket(raw, 0, 64)
        assertFalse("不应残留 NUL", text.contains('\u0000'))
        assertEquals(realPacket, text)
        assertTrue(NxBeaconParser.looksLikeBeacon(text))
    }

    @Test
    fun `从 status 的 cameras 字段取出相机`() {
        val beacons = NxBeaconParser.parseCamerasField(realStatusJson)
        assertEquals(1, beacons.size)
        assertEquals("192.168.5.39", beacons[0].ip)
        assertEquals("NX500", beacons[0].model)
        assertEquals("a0:21:95:9f:a1:ab", beacons[0].mac)
    }

    @Test
    fun `cameras 为空或缺字段时不崩`() {
        assertTrue(NxBeaconParser.parseCamerasField("""{"cameras":[]}""").isEmpty())
        assertTrue(NxBeaconParser.parseCamerasField("""{}""").isEmpty())
        assertTrue(NxBeaconParser.parseCamerasField("not json").isEmpty())
    }

    @Test
    fun `packet 缺失时仍能拿到 ip`() {
        val beacons = NxBeaconParser.parseCamerasField("""{"cameras":[{"ip":"1.2.3.4"}]}""")
        assertEquals(1, beacons.size)
        assertEquals("1.2.3.4", beacons[0].ip)
        assertEquals(null, beacons[0].model)
    }

    @Test
    fun `非 NX 报文不会被误判`() {
        assertFalse(NxBeaconParser.looksLikeBeacon("SOME_OTHER|1|2|3|"))
        assertFalse(NxBeaconParser.looksLikeBeacon(""))
    }

    @Test
    fun `字段缺失的报文解析为 null 而不是空串`() {
        val b = NxBeaconParser.parse("10.0.0.5", "NX_REMOTE|0.9|||")
        assertEquals(null, b.model)
        assertEquals(null, b.firmware)
        assertEquals(null, b.mac)
    }
}
