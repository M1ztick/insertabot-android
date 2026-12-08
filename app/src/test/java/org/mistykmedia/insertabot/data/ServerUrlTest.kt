package org.mistykmedia.insertabot.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlTest {

    @Test
    fun `a bare host gets https`() {
        assertEquals("https://bot.example.com", ServerUrl.normalize("  bot.example.com/ "))
    }

    @Test
    fun `an explicit scheme is kept`() {
        assertEquals("http://bot.example.com", ServerUrl.normalize("http://bot.example.com//"))
    }

    @Test
    fun `blank stays blank`() {
        assertEquals("", ServerUrl.normalize("   "))
    }

    @Test
    fun `https addresses are accepted, with or without a scheme`() {
        assertNull(ServerUrl.problem("bot.example.com"))
        assertNull(ServerUrl.problem("https://bot.example.com/path"))
    }

    @Test
    fun `plain http is refused, since the sign-in travels with every request`() {
        assertNotNull(ServerUrl.problem("http://bot.example.com"))
    }

    @Test
    fun `nonsense and blanks are refused`() {
        assertNotNull(ServerUrl.problem(""))
        assertNotNull(ServerUrl.problem("https://"))
        assertNotNull(ServerUrl.problem("not a url at all"))
    }

    @Test
    fun `the same server is recognized however it was typed`() {
        assertTrue(ServerUrl.same("Bot.Example.com", "https://bot.example.com/"))
        assertFalse(ServerUrl.same("bot.example.com", "other.example.com"))
    }

    @Test
    fun `display drops the scheme but keeps an unusual port and path`() {
        assertEquals("bot.example.com", ServerUrl.display("https://bot.example.com"))
        assertEquals("bot.example.com:8443/ib", ServerUrl.display("https://bot.example.com:8443/ib"))
    }
}
