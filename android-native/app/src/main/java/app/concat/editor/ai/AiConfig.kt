// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 TernakRejeki (TerKlipCut)

package app.concat.editor.ai

import android.content.Context
import android.content.Intent
import android.net.Uri

enum class AiMode(val id: String, val label: String) {
    GEMINI("gemini", "Gemini API (Gratis AI Studio)"),
    BRIDGE("bridge", "Custom Server / Local CLI Bridge");

    companion object {
        fun fromId(id: String?): AiMode = entries.firstOrNull { it.id == id } ?: GEMINI
    }
}

data class AiSettings(
    val mode: AiMode = AiMode.GEMINI,
    val geminiApiKey: String = "",
    val geminiModel: String = DEFAULT_GEMINI_MODEL,
    val bridgeUrl: String = DEFAULT_BRIDGE_URL,
    val bridgeToken: String = "",
) {
    val isReady: Boolean
        get() = when (mode) {
            AiMode.GEMINI -> geminiApiKey.isNotBlank()
            AiMode.BRIDGE -> bridgeUrl.isNotBlank()
        }

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_BRIDGE_URL = "http://127.0.0.1:8787/api/chat"
        const val AI_STUDIO_KEY_URL = "https://aistudio.google.com/apikey"
    }
}

object AiConfig {
    private const val PREFS = "terklipcut_ai_prefs"
    private const val KEY_MODE = "mode"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_GEMINI_MODEL = "gemini_model"
    private const val KEY_BRIDGE_URL = "bridge_url"
    private const val KEY_BRIDGE_TOKEN = "bridge_token"

    fun load(context: Context): AiSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AiSettings(
            mode = AiMode.fromId(prefs.getString(KEY_MODE, AiMode.GEMINI.id)),
            geminiApiKey = prefs.getString(KEY_GEMINI_API_KEY, "") ?: "",
            geminiModel = prefs.getString(KEY_GEMINI_MODEL, AiSettings.DEFAULT_GEMINI_MODEL)
                ?.ifBlank { AiSettings.DEFAULT_GEMINI_MODEL }
                ?: AiSettings.DEFAULT_GEMINI_MODEL,
            bridgeUrl = prefs.getString(KEY_BRIDGE_URL, AiSettings.DEFAULT_BRIDGE_URL)
                ?.ifBlank { AiSettings.DEFAULT_BRIDGE_URL }
                ?: AiSettings.DEFAULT_BRIDGE_URL,
            bridgeToken = prefs.getString(KEY_BRIDGE_TOKEN, "") ?: "",
        )
    }

    fun save(context: Context, settings: AiSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, settings.mode.id)
            .putString(KEY_GEMINI_API_KEY, settings.geminiApiKey.trim())
            .putString(KEY_GEMINI_MODEL, settings.geminiModel.trim().ifBlank { AiSettings.DEFAULT_GEMINI_MODEL })
            .putString(KEY_BRIDGE_URL, settings.bridgeUrl.trim().ifBlank { AiSettings.DEFAULT_BRIDGE_URL })
            .putString(KEY_BRIDGE_TOKEN, settings.bridgeToken.trim())
            .apply()
    }

    fun openAiStudioKeyPage(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(AiSettings.AI_STUDIO_KEY_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
