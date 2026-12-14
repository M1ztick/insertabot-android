package org.mistykmedia.insertabot.ui.chat

import org.mistykmedia.insertabot.data.ChatMessage
import org.mistykmedia.insertabot.data.ChatRole
import org.mistykmedia.insertabot.data.ContentPart

/**
 * History to resend when the reader retries the last turn.
 *
 * Everything after the final user message is dropped — the reply being replaced,
 * plus any error card the failed turn left behind. The user message itself is
 * kept, because it *is* the request being reissued and the agent replays the
 * whole history every turn.
 *
 * Returns null when there is nothing to retry, which is the signal to leave the
 * transcript untouched rather than send an empty turn.
 */
internal fun truncateForRetry(messages: List<ChatMessage>): List<ChatMessage>? {
    val lastUser = messages.indexOfLast { it.role == ChatRole.USER && !it.error }
    if (lastUser < 0) return null
    return messages.subList(0, lastUser + 1).toList()
}

/**
 * The transcript with the reply [interruptedId] names taken out, ready for that
 * reply to be streamed in again.
 *
 * A reply cut off by a dropped socket stays on screen as a partial. When the
 * agent resumes the turn it replays the reply from its first chunk, not from
 * where the socket died, so the partial has to go: kept, the reader sees the
 * opening of the answer twice, and the next turn sends both copies back to the
 * agent as history. Only an assistant message is ever removed.
 */
internal fun withoutInterrupted(messages: List<ChatMessage>, interruptedId: String?): List<ChatMessage> {
    if (interruptedId == null) return messages
    return messages.filterNot { it.id == interruptedId && it.role == ChatRole.ASSISTANT }
}

/**
 * Give the message [from] the id [to], dropping any other message already
 * using [to] so ids stay unique (the transcript list is keyed on them).
 *
 * Used when a resumed reply was started under a placeholder id and the agent
 * then names the message: the next turn sends this id back, and one the agent
 * does not recognise is stored as a second copy of the reply.
 */
internal fun rekeyed(messages: List<ChatMessage>, from: String, to: String): List<ChatMessage> {
    if (from == to) return messages
    return messages.filterNot { it.id == to }.map { if (it.id == from) it.copy(id = to) else it }
}

/**
 * [parts] with [delta] added to the reply's text, leaving every other part as
 * it is. Streamed text extends the last text part, or starts a new one after a
 * tool or file part.
 */
internal fun withModelText(parts: List<ContentPart>, delta: String): List<ContentPart> {
    if (delta.isEmpty()) return parts
    val last = parts.lastOrNull()
    return if (last is ContentPart.Text) {
        parts.dropLast(1) + ContentPart.Text(last.text + delta)
    } else {
        parts + ContentPart.Text(delta)
    }
}

/**
 * A line the app adds under a reply to say how its turn ended, or null when
 * the turn ended normally. [hadReply] is whether any text arrived.
 *
 * Shown on screen only, never sent to the Worker, so the model does not read
 * the app's own notes back as things it said.
 */
internal fun finishNote(finishReason: String?, hadReply: Boolean): String? = when (finishReason) {
    null -> null
    "length" -> "Reply cut off: it reached the length limit. Say \"continue\" to get the rest."
    "tool-calls" -> "Stopped at the step limit before finishing. Say \"continue\" to carry on."
    "content-filter" -> "Stopped by the content filter."
    "error" -> "Stopped by an error before finishing."
    else -> if (hadReply) null else "The model ended this turn without writing a reply."
}
