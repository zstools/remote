// z:\ba-noi\android\app\src\main\java\com\banoi\remote\Config.kt
package com.banoi.remote

import android.content.Context
import kotlin.random.Random

object Config {
    private const val PREFS_NAME = "banoi_remote_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_PIN = "device_pin"
    private const val KEY_TOKEN = "room_token"

    // Pre-configured Render signaling server & room token
    const val DEFAULT_SERVER_URL = "wss://remote-ydfr.onrender.com"
    const val DEFAULT_TOKEN = "giadinh2026"

    fun getServerUrl(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
    }

    fun setServerUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, url.trim())
            .apply()
    }

    fun getToken(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_TOKEN, DEFAULT_TOKEN) ?: DEFAULT_TOKEN
    }

    fun setToken(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOKEN, token.trim())
            .apply()
    }

    fun getOrCreatePin(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PIN, null)
        if (!existing.isNullOrBlank()) return existing

        val pin = Random.nextInt(100000, 999999).toString()
        prefs.edit().putString(KEY_PIN, pin).apply()
        return pin
    }
}
