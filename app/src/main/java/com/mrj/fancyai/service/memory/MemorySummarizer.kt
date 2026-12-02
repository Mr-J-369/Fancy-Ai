package com.mrj.fancyai.service.memory

import android.content.Context
import com.mrj.fancyai.service.llm.AssistantProtocol
import com.mrj.fancyai.service.llm.LlmEngineClient
import com.mrj.fancyai.service.llm.LlmInput
import com.mrj.fancyai.service.llm.LlmRequest
import com.mrj.fancyai.service.llm.MacroBus
import com.mrj.fancyai.service.llm.complete
import com.mrj.fancyai.ui.characters.CharacterCard
import com.mrj.fancyai.ui.settings.LlmSettingsStore
import com.mrj.fancyai.ui.settings.runtime
import com.mrj.fancyai.ui.settings.sessionConfig

/** Summarizes memory records through whichever engine is selected for chat: llama, LiteRT or any cloud provider. */
internal object MemorySummarizer {
    private const val INSTRUCTION =
        "Summarize the following in 2-3 short third-person sentences, keeping the key facts, names and events. Output only the summary."

    /** Runs on the selected engine under the Assistant Protocol so in-world content summarizes as in-world; throws on engine failure. */
    suspend fun summarize(app: Context, client: LlmEngineClient, character: CharacterCard, raw: String): String {
        val settings = LlmSettingsStore.snapshot(app) ?: throw IllegalStateException("No engine settings")
        val bus = MacroBus(app, character)
        val system = AssistantProtocol.systemInstruction(settings.runtime, bus, listOf(INSTRUCTION))
        val request = LlmRequest(
            config = settings.sessionConfig(systemInstruction = system),
            input = LlmInput(text = raw),
            thinking = false,
        )
        return client.generate(request).complete().text.trim().takeIf(String::isNotBlank)
            ?: throw IllegalStateException("The engine returned an empty summary")
    }
}
