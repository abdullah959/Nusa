package com.wangzan101.mika.chat

import android.content.Context

/**
 * How long answers should be, chosen with the Short toggle in the chat bar.
 *
 * The choice is kept per chat and as a global default for new chats (see [AnswerLengthStore]).
 * It reaches the model only through the system prompt ([directive] appended by the task prompt
 * assembly and by the front-desk brain), never by editing the user's message, so the visible
 * history and the conversation title stay exactly what the user typed.
 *
 * Length governs how much is written, not how much work is done: tool use and task completeness
 * are explicitly out of scope in every directive.
 */
enum class AnswerLength(
    /** Stable value written to preferences; never rename these. */
    val storageValue: String,
    /** Soft ceiling for the final answer, in words. The directive states it as a budget. */
    val maxAnswerWords: Int,
) {
    SHORT("short", 80),
    MEDIUM("medium", 300),
    LONG("long", 1200),
    ;

    fun directive(): String = when (this) {
        SHORT -> """
            ## Answer length: Short
            The user chose Short answers. This controls how much you write, never how much work you do:
            still use tools and finish the task completely.
            - Final answer: at most about $maxAnswerWords words, ideally 1-3 short sentences. Lead with the answer or result.
            - No preamble, no recap of the request, no closing offers, no headings, and no bullet list unless the user asked for a list or the answer is unusable without one.
            - Progress notes while working: one short phrase each, only when something actually changes.
            - If essential detail would be lost, give the short answer first and name the one thing worth asking about; do not smuggle in the long version.
            - Self-check before finishing: if the draft is longer than the budget, cut it down instead of sending it as is. Code, quoted text, and data the user explicitly asked for are exempt from the word budget, but keep any explanation around them this short.
        """.trimIndent()
        MEDIUM, LONG -> "Give a clear, detailed answer proportionate to the task. Lead with the result, " +
            "use short paragraphs, helpful headings or lists where useful, and bold only a few key words. " +
            "Explain evidence and practical next steps. Avoid padding and repetition."
    }

    companion object {
        val DEFAULT = MEDIUM

        /** Parses a stored value; anything unknown (including null) falls back to [DEFAULT]. */
        fun parse(raw: String?): AnswerLength =
            entries.firstOrNull { it.storageValue == raw?.trim()?.lowercase() } ?: DEFAULT

        /** Per-chat choice wins over the global default; either may be absent. */
        fun resolve(perChat: String?, globalDefault: String?): AnswerLength =
            if (perChat != null) parse(perChat) else parse(globalDefault)

        /** Appends this length's directive to a system prompt, leaving the prompt otherwise untouched. */
        fun withDirective(basePrompt: String, length: AnswerLength): String =
            if (basePrompt.isBlank()) length.directive() else "$basePrompt\n\n${length.directive()}"
    }
}

/**
 * Persists the answer-length choice in SharedPreferences: one key per chat plus a global
 * default. Choosing a length in a chat stores it for that chat and also makes it the global
 * default, so a new chat starts from the last choice instead of resetting. Choosing before the
 * first message (no conversation id yet) stores only the global default, which the new chat
 * then resolves through [get].
 */
object AnswerLengthStore {
    private const val PREFS = "answer_length"
    const val GLOBAL_KEY = "global_default"

    fun chatKey(conversationId: String): String = "chat:$conversationId"

    fun get(context: Context, conversationId: String?): AnswerLength {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AnswerLength.resolve(
            perChat = conversationId?.let { prefs.getString(chatKey(it), null) },
            globalDefault = prefs.getString(GLOBAL_KEY, null),
        )
    }

    fun set(context: Context, conversationId: String?, length: AnswerLength) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(GLOBAL_KEY, length.storageValue)
        if (conversationId != null) edit.putString(chatKey(conversationId), length.storageValue)
        edit.apply()
    }
}
