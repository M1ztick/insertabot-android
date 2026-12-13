package org.mistykmedia.insertabot.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mistykmedia.insertabot.data.ChatMessage
import org.mistykmedia.insertabot.data.ChatRole
import org.mistykmedia.insertabot.data.ContentPart

/**
 * Retry rewrites the transcript before resending it, and the agent replays
 * whatever it is handed. Keeping a dead reply in that history would feed the
 * model its own rejected answer as context for the replacement.
 */
class ChatHistoryTest {

    private fun user(text: String) =
        ChatMessage(id = text, role = ChatRole.USER, text = text)

    private fun assistant(text: String) =
        ChatMessage(id = text, role = ChatRole.ASSISTANT, text = text)

    @Suppress("SameParameterValue")
    private fun error(text: String) =
        ChatMessage(id = text, role = ChatRole.SYSTEM, text = text, error = true)

    @Test
    fun `retry drops the reply but keeps the question`() {
        val history = listOf(user("q1"), assistant("a1"), user("q2"), assistant("a2"))
        assertEquals(listOf("q1", "a1", "q2"), truncateForRetry(history)?.map { it.text })
    }

    @Test
    fun `retry drops an error card left by a failed turn`() {
        val history = listOf(user("q1"), error("Not connected to the Worker."))
        assertEquals(listOf("q1"), truncateForRetry(history)?.map { it.text })
    }

    @Test
    fun `retry drops a partial streamed reply`() {
        val history = listOf(user("q1"), assistant("half an ans"))
        assertEquals(listOf("q1"), truncateForRetry(history)?.map { it.text })
    }

    @Test
    fun `a transcript with no user turn has nothing to retry`() {
        assertNull(truncateForRetry(emptyList()))
        assertNull(truncateForRetry(listOf(assistant("greeting"))))
        assertNull(truncateForRetry(listOf(error("Not connected to the Worker."))))
    }

    @Test
    fun `retrying twice is idempotent`() {
        val history = listOf(user("q1"), assistant("a1"))
        val once = truncateForRetry(history)!!
        assertEquals(once.map { it.text }, truncateForRetry(once)?.map { it.text })
    }

    @Test
    fun `resuming drops the partial reply the server is about to replay`() {
        val history = listOf(user("q1"), assistant("a1"), user("q2"), assistant("half"))
        assertEquals(
            listOf("q1", "a1", "q2"),
            withoutInterrupted(history, "half").map { it.text },
        )
    }

    @Test
    fun `resuming with nothing interrupted leaves the transcript alone`() {
        val history = listOf(user("q1"), assistant("a1"))
        assertEquals(history, withoutInterrupted(history, null))
        assertEquals(history, withoutInterrupted(history, "unknown"))
    }

    @Test
    fun `resuming never drops a user message that shares the id`() {
        val history = listOf(user("same"), assistant("a1"))
        assertEquals(history, withoutInterrupted(history, "same"))
    }

    @Test
    fun `a placeholder reply takes the id the server replays it under`() {
        val history = listOf(user("q1"), assistant("placeholder"))
        val rekeyed = rekeyed(history, from = "placeholder", to = "server-id")
        assertEquals(listOf("q1", "server-id"), rekeyed.map { it.id })
        assertEquals(listOf("q1", "placeholder"), rekeyed.map { it.text })
    }

    @Test
    fun `rekeying replaces a stale copy already stored under the new id`() {
        val stale = ChatMessage(id = "server-id", role = ChatRole.ASSISTANT, text = "stale")
        val history = listOf(user("q1"), stale, assistant("placeholder"))
        val rekeyed = rekeyed(history, from = "placeholder", to = "server-id")
        assertEquals(listOf("q1", "server-id"), rekeyed.map { it.id })
        assertEquals(listOf("q1", "placeholder"), rekeyed.map { it.text })
    }

    @Test
    fun `rekeying to the same id changes nothing`() {
        val history = listOf(user("q1"), assistant("a1"))
        assertEquals(history, rekeyed(history, from = "a1", to = "a1"))
    }

    @Test
    fun `streamed text extends the last text part`() {
        val parts = listOf(ContentPart.Text("Hel"))
        assertEquals(listOf(ContentPart.Text("Hello")), withModelText(parts, "lo"))
    }

    @Test
    fun `streamed text after a tool part starts a new text part and keeps the tool part`() {
        val tool = ContentPart.Raw("""{"type":"tool-read_file","toolCallId":"t1"}""")
        val parts = listOf(ContentPart.Text("Reading."), tool)
        assertEquals(
            listOf(ContentPart.Text("Reading."), tool, ContentPart.Text("Done.")),
            withModelText(parts, "Done.")
        )
    }

    @Test
    fun `an empty delta leaves the parts alone`() {
        val parts = listOf(ContentPart.Text("x"))
        assertEquals(parts, withModelText(parts, ""))
    }

    @Test
    fun `a normal finish adds no note`() {
        assertNull(finishNote("stop", hadReply = true))
        assertNull(finishNote(null, hadReply = false))
    }

    @Test
    fun `early finishes and empty replies get a note`() {
        assertEquals(true, finishNote("length", hadReply = true)?.contains("length limit"))
        assertEquals(true, finishNote("tool-calls", hadReply = true)?.contains("step limit"))
        assertEquals(true, finishNote("stop", hadReply = false)?.contains("without writing a reply"))
    }
}
