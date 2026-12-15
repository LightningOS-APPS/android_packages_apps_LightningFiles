/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.telegram

import android.content.Context
import android.text.format.Formatter
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal object TelegramUploadGuard {
    private const val PREFS_NAME = "telegram_upload_guard_prefs"
    private const val BURST_WINDOW_MS = 15L * 60L * 1000L
    private const val DAILY_WINDOW_MS = 24L * 60L * 60L * 1000L
    private const val MIN_UPLOAD_GAP_MS = 1500L

    private const val MAX_BURST_FILES = 15
    private const val MAX_BURST_BYTES = 4L * 1024L * 1024L * 1024L
    private const val MAX_DAILY_FILES = 80
    private const val MAX_DAILY_BYTES = 20L * 1024L * 1024L * 1024L

    private val lock = Any()
    private val floodWaitRegex = Regex("""(?:FLOOD_WAIT_|retry after )(\d+)""", RegexOption.IGNORE_CASE)

    @Throws(IOException::class)
    fun checkBeforeUpload(context: Context, accountUuid: String, pendingBytes: Long) {
        if (pendingBytes <= 0L) return
        val sleepMs: Long
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val cooldownUntil = prefs.getLong("cooldown_$accountUuid", 0L)
            if (cooldownUntil > now) {
                val remainSec = ((cooldownUntil - now) / 1000L).coerceAtLeast(1L)
                val remainLabel = if (remainSec >= 60L) "${(remainSec + 59L) / 60L} min" else "${remainSec}s"
                throw IOException(
                    "Telegram anti-ban protection: Rate limit cooldown active ($remainLabel remaining). " +
                        "Continuing now conflicts with Telegram's policy and may trigger an account ban. " +
                        "Please cancel and continue later."
                )
            }

            val events = loadPrunedEvents(prefs.getString("events_$accountUuid", null), now)
            val burstEvents = events.filter { now - it.first <= BURST_WINDOW_MS }
            val burstCount = burstEvents.size
            val burstBytes = burstEvents.sumOf { it.second }
            if (burstCount >= MAX_BURST_FILES || (burstCount > 0 && burstBytes + pendingBytes > MAX_BURST_BYTES)) {
                val usedLabel = Formatter.formatShortFileSize(context, burstBytes)
                throw IOException(
                    "Telegram anti-ban protection: High upload volume detected ($burstCount files, $usedLabel in 15 min). " +
                        "Uploading too much at once conflicts with Telegram's policy and may trigger an account ban. " +
                        "Please cancel and continue later."
                )
            }

            val dailyCount = events.size
            val dailyBytes = events.sumOf { it.second }
            if (dailyCount >= MAX_DAILY_FILES || (dailyCount > 0 && dailyBytes + pendingBytes > MAX_DAILY_BYTES)) {
                val usedLabel = Formatter.formatShortFileSize(context, dailyBytes)
                throw IOException(
                    "Telegram anti-ban protection: Daily upload limit reached ($dailyCount files, $usedLabel in 24h). " +
                        "Heavy bulk uploads conflict with Telegram's policy and may trigger an account ban. " +
                        "Please cancel and continue later."
                )
            }

            val lastAt = prefs.getLong("last_at_$accountUuid", 0L)
            sleepMs = (lastAt + MIN_UPLOAD_GAP_MS - now).coerceAtLeast(0L)
        }
        if (sleepMs > 0L) {
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun recordUpload(context: Context, accountUuid: String, bytes: Long) {
        if (bytes <= 0L) return
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val events = loadPrunedEvents(prefs.getString("events_$accountUuid", null), now).toMutableList()
            events += now to bytes
            val arr = JSONArray()
            for ((ts, sz) in events) {
                arr.put(JSONObject().put("t", ts).put("b", sz))
            }
            prefs.edit()
                .putString("events_$accountUuid", arr.toString())
                .putLong("last_at_$accountUuid", now)
                .apply()
        }
    }

    fun toAntiBanExceptionIfFlood(
        context: Context,
        accountUuid: String,
        errorCode: Int,
        errorMessage: String
    ): IOException? {
        val isFlood = errorCode == 420 || errorMessage.contains("FLOOD_WAIT", ignoreCase = true)
        if (!isFlood) return null
        val waitSec = floodWaitRegex.find(errorMessage)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 60L
        val cooldownSec = maxOf(waitSec, 60L)
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putLong("cooldown_$accountUuid", System.currentTimeMillis() + cooldownSec * 1000L)
                .apply()
        }
        val waitLabel = if (cooldownSec >= 60L) "${(cooldownSec + 59L) / 60L} min" else "${cooldownSec}s"
        return IOException(
            "Telegram anti-ban protection: Telegram rate limit triggered (${waitLabel} cooldown). " +
                "Continuing now conflicts with Telegram's policy and may trigger an account ban. " +
                "Please cancel and continue later."
        )
    }

    private fun loadPrunedEvents(raw: String?, now: Long): List<Pair<Long, Long>> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val t = obj.optLong("t", 0L)
                    val b = obj.optLong("b", 0L)
                    if (t > 0L && now - t <= DAILY_WINDOW_MS) {
                        add(t to b)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
