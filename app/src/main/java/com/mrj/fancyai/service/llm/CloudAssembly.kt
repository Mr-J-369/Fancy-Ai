package com.mrj.fancyai.service.llm

import com.mrj.fancyai.ui.settings.SystemPrompt

/** Cloud turn assembly. Collects all optional context; CloudContextPolicy fits it to the known window. */
internal object CloudAssembly {
    fun systemInstruction(macros: MacroBus, instructions: List<String>, imageInstruction: String? = null): String {
        return (listOf(com.mrj.fancyai.ui.settings.readAssistantInstruction(macros.context)) + instructions + listOfNotNull(imageInstruction))
            .asSequence().filter(String::isNotBlank).joinToString("\n\n", transform = macros::text)
    }

    fun compile(
        macros: MacroBus,
        savedPrompt: SystemPrompt? = null,
        message: String,
        instructions: List<String> = emptyList(),
        context: List<String> = emptyList(),
        optionalContext: List<String> = emptyList(),
        imagePath: String? = null,
        includeIdentity: Boolean = true,
        triggerMessage: String = message,
        triggerContext: List<String> = emptyList(),
    ): AssistantTurn {
        val imageInstruction = ImagePrompt.requestedInstruction(macros, triggerMessage)
        return if (imageInstruction != null) {
            val system = systemInstruction(
                macros,
                (if (includeIdentity) AssistantProtocol.identityContext(macros) else emptyList()) + triggerContext,
                imageInstruction,
            )
            AssistantTurn(systemInstruction = system, input = LlmInput(text = macros.text(triggerMessage), imagePath = imagePath), imageRequested = true)
        } else {
            val system = systemInstruction(
                macros,
                listOf(savedPrompt?.instruction.orEmpty()) + instructions +
                    (if (includeIdentity) AssistantProtocol.identityContext(macros) else emptyList()) +
                    context + optionalContext,
            )
            val action = message.takeIf(String::isNotBlank)?.let { "Current action:\n${macros.text(it)}" }.orEmpty()
            AssistantTurn(
                systemInstruction = system,
                input = LlmInput(text = action, imagePath = imagePath),
            )
        }
    }
}
