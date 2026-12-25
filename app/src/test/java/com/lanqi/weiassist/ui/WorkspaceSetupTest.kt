package com.lanqi.weiassist.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceSetupTest {
    private val url = "https://claude.ai/oauth/authorize?code=true&client_id=9d1c250a-e61b-44d9-88ed-5944d1962f5e&response_type=code&scope=user%3Ainference&state=abc_DEF-123"

    @Test fun `a link the agent broke over rows is one link`() {
        val rows = listOf("Browser didn't open? Use the url below to sign in", "") + url.chunked(40) + listOf("", "Paste code here if prompted >")
        assertEquals(url, signInLink(rows, 40)?.url)
    }

    @Test fun `indented, with room at the edge`() {
        val rows = url.chunked(36).map { "  $it" } + listOf("", "  Esc to cancel")
        assertEquals(url, signInLink(rows, 40)?.url)
    }

    @Test fun `text right below a link that fills its row isn't part of it`() {
        val link = "https://claude.ai/oauth/authorize?a=1234" // 40
        assertEquals(link, signInLink(listOf(link, "Paste code here if prompted >"), 40)?.url)
    }

    @Test fun `a short link doesn't take the next row`() =
        assertEquals("https://auth.openai.com/codex/device", signInLink(listOf("Open https://auth.openai.com/codex/device", "ABCD-1234"), 60)?.url)

    @Test fun `the newest one counts`() =
        assertEquals("https://x.ai/login?n=2", signInLink(listOf("https://x.ai/login?n=1", "again:", "https://x.ai/login?n=2"), 60)?.url)

    @Test fun `with the keyboard up only its beginning is there, and the whole one is kept`() {
        val rows = url.chunked(40)
        val whole = signInLink(rows + "", 40)!!
        assertEquals(SignInLink(url, cut = false), whole)
        val part = signInLink(rows.dropLast(1) + "  (1-3 of 9 lines)", 40)!!
        assertEquals(true, part.cut)
        assertEquals(whole, part.orWhole(whole))
        assertEquals(whole, whole.orWhole(part))
        val other = SignInLink("https://x.ai/login")
        assertEquals(other, other.orWhole(whole))
    }

    @Test fun `other addresses are not offered`() {
        assertNull(signInLink(listOf("see https://github.com/termux/termux-app/issues/1", "http://localhost:8080/login"), 60))
        assertNull(signInLink(listOf("https://example.com/docs?next=/login"), 60))
        assertNull(signInLink(emptyList(), 60))
    }

    @Test fun `a project's name becomes a folder in the home folder`() {
        assertEquals("~/my-project", projectFolder("my-project"))
        assertEquals("~/My-first-app", projectFolder(" My first app "))
        assertEquals("~/图书馆", projectFolder("图书馆"))
        assertEquals("~/a-b", projectFolder("a/../b".replace("..", "").replace("//", "/")))
        assertEquals("~/", projectFolder("..")) // the home folder, which the sheet refuses
        assertEquals("~/", projectFolder("  "))
        assertEquals("~/cash", projectFolder("\$(cash)"))
    }

    @Test fun `a path stays a path`() {
        assertEquals("~/work/app", projectFolder("~/work/app"))
        assertEquals("/data/data/com.termux/files/home/x", projectFolder("/data/data/com.termux/files/home/x"))
    }

    @Test fun `the name filled in is free`() {
        assertEquals("my-project", freeProject(emptyList()))
        assertEquals("my-project-3", freeProject(listOf("/h/my-project", "/h/my-project-2/", "/h/other")))
    }
}
