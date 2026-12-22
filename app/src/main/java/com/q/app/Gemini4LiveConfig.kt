package com.q.app

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

object Gemini4LiveConfig {
    const val DEFAULT_MODEL = "gemini-4-live"
    const val DEFAULT_MODEL_RESOURCE = "models/gemini-4-live"
    const val WS_ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    fun wsUrl(apiKey: String): String =
        "$WS_ENDPOINT?key=${Uri.encode(apiKey.trim())}"

    /**
     * Spec-compliant setup payload for Gemini 4 Live (models/gemini-4-live):
     * - AUDIO response modality + input/output transcriptions (TEXT-only is refused)
     * - Fast default omits thinkingConfig; optional LOW/MEDIUM/HIGH thinkingLevel
     * - Omits unsupported thinkingBudget and explicit proactiveAudio=false
     */
    fun buildSetupJson(
        systemInstruction: String = "",
        voiceName: String = "Kore",
        thinkingLevel: String? = null
    ): String {
        val genConfig = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            if (voiceName.isNotBlank()) {
                put(
                    "speechConfig",
                    JSONObject().put(
                        "voiceConfig",
                        JSONObject().put(
                            "prebuiltVoiceConfig",
                            JSONObject().put("voiceName", voiceName)
                        )
                    )
                )
            }
            val level = thinkingLevel?.trim()?.uppercase()
            if (level in setOf("MINIMAL", "LOW", "MEDIUM", "HIGH")) {
                put("thinkingConfig", JSONObject().put("thinkingLevel", level))
            }
        }

        val setup = JSONObject().apply {
            put("model", DEFAULT_MODEL_RESOURCE)
            put("generationConfig", genConfig)
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            if (systemInstruction.isNotBlank()) {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemInstruction))
                    )
                )
            }
        }

        return JSONObject().put("setup", setup).toString()
    }
}