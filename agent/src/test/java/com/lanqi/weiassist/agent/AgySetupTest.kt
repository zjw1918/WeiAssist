package com.lanqi.weiassist.agent

import com.lanqi.weiassist.agy.AgyOption
import com.lanqi.weiassist.agy.AgyOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgySetupTest {
    @Test fun `reads where the installation stands`() {
        val done = AgySetup.parse("installing=0\ncode=0\nversion=agy version 1.6.1\n--- log ---\nInstalled.\n")
        assertEquals("1.6.1", done.version)
        assertNull(done.failedCode)
        assertEquals("Installed.", done.log)
        val failed = AgySetup.parse("installing=0\ncode=20\n--- log ---\nno build\n")
        assertNull(failed.version)
        assertEquals(20, failed.failedCode)
        val none = AgySetup.parse("installing=0\ncode=\n--- log ---\n")
        assertEquals(AgySetup.Status(), none)
        // An earlier run's code says nothing about the one running now.
        AgySetup.parse("installing=1\ncode=20\n--- log ---\n").let { assertTrue(it.installing); assertNull(it.failedCode) }
    }

    @Test fun `the models are kept as listed`() {
        val o = AgyOptions(listOf(AgyOption("neon", "Neon")), "neon", listOf(AgyOption("low", "Low")), "low")
        assertEquals(o, AgySetup.optionsFrom(AgySetup.optionsJson(o)))
        assertNull(AgySetup.optionsFrom("{}"))
    }

    @Test fun `the tool permission is agy's own setting, the rest of its file kept`() {
        assertEquals("request-review", AgySetup.toolPermissionOf(""))
        assertEquals("request-review", AgySetup.toolPermissionOf("{\"model\": \"x\"}"))
        assertEquals("always-proceed", AgySetup.toolPermissionOf("{\"toolPermission\": \"always-proceed\"}"))
        assertNull(AgySetup.toolPermissionOf("not json"))
        val set = org.json.JSONObject(AgySetup.withToolPermission("{\"model\": \"x\", \"toolPermission\": \"strict\"}", "always-proceed")!!)
        assertEquals("always-proceed", set.getString("toolPermission"))
        assertEquals("x", set.getString("model"))
        assertEquals("strict", org.json.JSONObject(AgySetup.withToolPermission("", "strict")!!).getString("toolPermission"))
        assertNull(AgySetup.withToolPermission("{broken", "strict"))
    }
}
