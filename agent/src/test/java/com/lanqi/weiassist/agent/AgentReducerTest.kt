package com.lanqi.weiassist.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentReducerTest {
    private val base = AgentState(modelId = "gpt-6.1-sol", thinkingLevel = "medium")

    private fun msg(type: String, vararg pairs: Pair<String, Any?>) = JSONObject().put("type", type).apply {
        pairs.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
    }

    private fun model(id: String, vararg levels: String) =
        JSONObject().put("id", id).put("name", id).put("thinkingLevels", JSONArray(levels.toList())).put("contextWindow", 272000).put("input", JSONArray(listOf("text", "image")))

    private fun status(credential: String?, vararg models: JSONObject) = msg(
        "status",
        "providers" to JSONArray().put(
            JSONObject().put("id", "openai").put("name", "OpenAI")
                .put("credential", credential ?: JSONObject.NULL)
                .put("methods", JSONArray().put(JSONObject().put("type", "oauth").put("name", "OpenAI (ChatGPT subscription)").put("label", "Sign in with ChatGPT").put("subscription", true))
                    .put(JSONObject().put("type", "api_key").put("name", "OpenAI API key")))
                .put("models", JSONArray(models.toList())),
        ),
    )

    private fun openai(credential: String?, vararg models: JSONObject) = JSONObject().put("id", "openai").put("name", "OpenAI")
        .put("credential", credential ?: JSONObject.NULL)
        .put("methods", JSONArray().put(JSONObject().put("type", "api_key").put("name", "OpenAI API key")))
        .put("models", JSONArray(models.toList()))

    private fun deepseek(credential: String?) = JSONObject().put("id", "deepseek").put("name", "DeepSeek")
        .put("credential", credential ?: JSONObject.NULL)
        .put("methods", JSONArray().put(JSONObject().put("type", "api_key").put("name", "DeepSeek API key")))
        .put("models", JSONArray().put(model("deepseek-v4-pro", "high", "max")).put(model("deepseek-flash", "low", "high", "max")))

    private fun reduce(s: AgentState, m: JSONObject) = AgentReducer.reduce(s, m)

    @Test fun `signing in to DeepSeek makes it the provider in use, with its default model`() {
        val shown = reduce(base, statusOf(openai("api_key", model("gpt-6.1-sol", "low", "medium")), deepseek(null))).state
        assertEquals("openai", shown.providerId)
        val signingIn = shown.copy(screen = Screen.SigningIn("deepseek", AuthMethod("api_key", "DeepSeek API key", null, false), Screen.Connected))
        val r = reduce(signingIn, msg("login_done", "provider" to "deepseek"))
        assertEquals(Effect.SignedIn, r.effect)
        assertEquals("deepseek", r.state.providerId)
        assertEquals("deepseek-flash", r.state.modelId)
        assertEquals("high", r.state.thinkingLevel) // DeepSeek has no "medium": the next level up
        assertEquals("deepseek", reduce(r.state, statusOf(openai("api_key", model("gpt-6.1-sol", "low")), deepseek("api_key"))).state.providerId)
    }

    @Test fun `signing out of the provider in use moves to another signed-in one`() {
        val s = reduce(base.copy(providerId = "deepseek"), statusOf(openai("api_key", model("gpt-6.1-sol", "low", "medium")), deepseek(null))).state
        assertEquals("openai", s.providerId)
        assertEquals(Screen.Connected, s.screen)
        assertEquals("gpt-6.1-sol", s.modelId)
    }

    @Test fun `selecting a provider restores its last model, or its default`() {
        val s = reduce(base, statusOf(openai("api_key", model("gpt-6.1-sol", "low", "medium")), deepseek("api_key"))).state
        assertEquals("deepseek-v4-pro", AgentReducer.selectProvider(s, "deepseek", "deepseek-v4-pro").modelId)
        assertEquals("deepseek-flash", AgentReducer.selectProvider(s, "deepseek", null).modelId)
        val notSignedIn = reduce(base, statusOf(openai("api_key", model("gpt-6.1-sol", "low")), deepseek(null))).state
        assertEquals("openai", AgentReducer.selectProvider(notSignedIn, "deepseek", null).providerId)
    }

    @Test fun `cancelling a sign-in started from the providers tab goes back there`() {
        val s = base.copy(screen = Screen.SigningIn("deepseek", AuthMethod("api_key", "k", null, false), Screen.Connected))
        assertEquals(Screen.Connected, reduce(s, msg("login_failed", "message" to "cancelled")).state.screen)
    }

    @Test fun `signed-out status shows the welcome screen with Pi's two methods`() {
        val s = reduce(base, status(null)).state
        assertEquals(Screen.Welcome, s.screen)
        assertEquals(listOf("oauth", "api_key"), s.provider!!.methods.map { it.type })
        assertTrue(s.provider!!.methods.first().subscription)
    }

    @Test fun `who skips the welcome screen stays past it until something needs a provider`() {
        val s = AgentReducer.skipWelcome(reduce(base, status(null)).state, true)
        assertEquals(Screen.Connected, s.screen)
        assertEquals(false, s.hasProvider)
        assertEquals(Screen.Connected, reduce(s, status(null)).state.screen) // Pi reports again, or the app starts again
        assertEquals(Screen.Welcome, AgentReducer.skipWelcome(s, false).screen)
        val signedIn = reduce(reduce(s, msg("login_done", "provider" to "openai")).state, status("api_key", model("gpt-6.1-sol", "low"))).state
        assertTrue(signedIn.hasProvider)
        assertEquals(Screen.Welcome, reduce(signedIn, status(null)).state.screen) // signed out later: as without skipping
    }

    @Test fun `signed-in status goes to the connected screen`() {
        assertEquals(Screen.Connected, reduce(base, status("oauth", model("gpt-6.1-sol", "low", "medium"))).state.screen)
    }

    @Test fun `status does not interrupt a sign-in in progress`() {
        val signingIn = base.copy(screen = Screen.SigningIn("openai", AuthMethod("oauth", "x", null, true)))
        assertTrue(reduce(signingIn, status(null)).state.screen is Screen.SigningIn)
    }

    @Test fun `a model this sign-in cannot use falls back to Pi's default`() {
        val s = reduce(base.copy(modelId = "gpt-5.4-mini"), status("oauth", model("gpt-6-luna", "off", "low"), model("gpt-6.1-sol", "low", "medium"), model("gpt-6.1-terra", "low", "medium"))).state
        assertEquals("gpt-6.1-terra", s.modelId)
    }

    @Test fun `without Pi's default the first model is chosen`() {
        assertEquals("gpt-6-luna", reduce(base.copy(modelId = "nope"), status("oauth", model("gpt-6-luna", "low"))).state.modelId)
    }

    @Test fun `a provider without a default starts with its first model that reads images`() {
        val textOnly = JSONObject().put("id", "t").put("name", "t").put("thinkingLevels", JSONArray()).put("contextWindow", 1000).put("input", JSONArray(listOf("text")))
        val other = JSONObject().put("id", "other").put("name", "Other").put("credential", "api_key")
            .put("methods", JSONArray().put(JSONObject().put("type", "api_key").put("name", "Other API key")))
            .put("models", JSONArray().put(textOnly).put(model("vision", "low")))
        val s = reduce(base.copy(providerId = "other", modelId = ""), statusOf(other)).state
        assertEquals("vision", s.modelId)
    }

    @Test fun `thinking level moves to the nearest supported level at or above it`() {
        val s = reduce(base.copy(modelId = "m", thinkingLevel = "off"), status("oauth", model("m", "low", "medium", "high"))).state
        assertEquals("low", s.thinkingLevel)
        val top = AgentReducer.selectModel(s.copy(thinkingLevel = "max"), "m")
        assertEquals("high", top.thinkingLevel) // nothing at or above "max": the highest the model has
    }

    @Test fun `auth url opens the browser and is remembered for reopening`() {
        val r = reduce(base.copy(signIn = SignInState(progress = "Listening…")), msg("auth_event", "event" to JSONObject().put("type", "auth_url").put("url", "https://auth.openai.com/x")))
        assertNull(r.state.signIn.progress)
        assertEquals(Effect.OpenBrowser("https://auth.openai.com/x"), r.effect)
        assertEquals("https://auth.openai.com/x", r.state.signIn.authUrl)
    }

    @Test fun `a device code is shown with its page, which the user opens`() {
        val e = JSONObject().put("type", "device_code").put("userCode", "ABCD-1234").put("verificationUri", "https://accounts.x.ai/device?code=ABCD-1234")
        val r = reduce(base, msg("auth_event", "event" to e))
        assertNull(r.effect)
        assertEquals("ABCD-1234", r.state.signIn.userCode)
        assertEquals("https://accounts.x.ai/device?code=ABCD-1234", r.state.signIn.authUrl)
    }

    @Test fun `a prompt appears and closes only when its own id closes`() {
        val open = reduce(base, msg("auth_prompt", "id" to "p1", "prompt" to JSONObject().put("type", "manual_code").put("message", "paste").put("placeholder", "http://127.0.0.1:1455/auth/callback"))).state
        assertEquals("manual_code", open.signIn.prompt!!.type)
        assertEquals(open, reduce(open, msg("auth_prompt_closed", "id" to "p2")).state)
        assertNull(reduce(open, msg("auth_prompt_closed", "id" to "p1")).state.signIn.prompt)
    }

    @Test fun `a choice Pi asks for keeps its options, and what Pi explains keeps its links`() {
        val options = org.json.JSONArray().put(JSONObject().put("id", "browser").put("label", "In the browser")).put(JSONObject().put("id", "device_code").put("label", "Code").put("description", "d"))
        val p = reduce(base, msg("auth_prompt", "id" to "p1", "prompt" to JSONObject().put("type", "select").put("message", "How?").put("options", options))).state.signIn.prompt!!
        assertEquals(listOf(PromptOption("browser", "In the browser", null), PromptOption("device_code", "Code", "d")), p.options)
        val info = JSONObject().put("type", "info").put("message", "m").put("links", org.json.JSONArray().put(JSONObject().put("url", "https://a.example")))
        assertEquals(SignInInfo("m", listOf("https://a.example" to "https://a.example")), reduce(base, msg("auth_event", "event" to info)).state.signIn.info)
    }

    @Test fun `login done connects and asks for the hello`() {
        val r = reduce(base.copy(screen = Screen.SigningIn("openai", AuthMethod("oauth", "x", null, true))), msg("login_done"))
        assertEquals(Screen.Connected, r.state.screen)
        assertEquals(Effect.SignedIn, r.effect)
    }

    @Test fun `a cancelled login is not shown as an error, a failed one is`() {
        assertNull(reduce(base, msg("login_failed", "message" to "cancelled")).state.signIn.error)
        assertEquals("boom", reduce(base, msg("login_failed", "message" to "boom")).state.signIn.error)
    }

    @Test fun `a runtime restart is passed on to the sessions`() {
        assertEquals(Effect.RuntimeRestarted, reduce(base, msg("runtime_restarted")).effect)
    }

    private fun gateway() = JSONObject().put("id", GatewayLink.PROVIDER_ID).put("name", "Gateway").put("credential", "api_key").put("custom", true)
        .put("methods", JSONArray().put(JSONObject().put("type", "api_key").put("name", "Gateway API key")))
        .put("models", JSONArray().put(model("codex/gpt-6.1-terra", "low", "high", "max")).put(model("codex/gpt-6.1-sol", "low", "high")))

    private fun statusOf(vararg providers: JSONObject) = msg("status", "providers" to JSONArray(providers.toList()))

    @Test fun `the gateway is never one of WeiAssist's providers, nor picked when signed out of them`() {
        val s = AgentReducer.reduce(base.copy(providerId = "deepseek"), statusOf(deepseek(null), gateway())).state
        assertEquals(listOf("deepseek"), s.providers.map { it.id })
        assertEquals(GatewayLink.PROVIDER_ID, s.gateway?.id)
        assertEquals(Screen.Welcome, s.screen) // the gateway doesn't count as signed in to WeiAssist
        assertEquals(ProviderSource.WeiAssist, s.source)
        assertEquals(AgentReducer.selectProvider(s, GatewayLink.PROVIDER_ID, null), s)
    }

    @Test fun `with the gateway as the source, it is the provider, and WeiAssist's choice comes back after`() {
        val signedIn = AgentReducer.reduce(base.copy(providerId = "deepseek"), statusOf(deepseek("api_key"), gateway())).state
        assertEquals("deepseek-flash", signedIn.modelId)
        val gw = AgentReducer.selectSource(signedIn, ProviderSource.Gateway, "deepseek", null)
        assertEquals(GatewayLink.PROVIDER_ID, gw.providerId)
        assertEquals("codex/gpt-6.1-terra", gw.modelId) // the gateway's first: its newest
        assertEquals("Gateway", gw.provider?.name)
        // Pi's next status keeps it so; WeiAssist's providers can't be chosen meanwhile.
        val again = AgentReducer.reduce(gw, statusOf(deepseek("api_key"), gateway())).state
        assertEquals(GatewayLink.PROVIDER_ID, again.providerId)
        assertEquals(again, AgentReducer.selectProvider(again, "deepseek", null))
        val back = AgentReducer.selectSource(again, ProviderSource.WeiAssist, "deepseek", "deepseek-v4-pro")
        assertEquals("deepseek" to "deepseek-v4-pro", back.providerId to back.modelId)
    }

    @Test fun `the gateway as the source needs no sign-in to WeiAssist, even before Pi lists it`() {
        val gw = AgentReducer.selectSource(base.copy(screen = Screen.Welcome), ProviderSource.Gateway, null, "codex/gpt-6.1-sol")
        assertEquals(Screen.Connected, gw.screen)
        assertEquals("codex/gpt-6.1-sol", gw.modelId)
        val listed = AgentReducer.reduce(gw, statusOf(deepseek(null), gateway())).state
        assertEquals(Screen.Connected, listed.screen)
        assertEquals("codex/gpt-6.1-sol", listed.modelId)
    }

    @Test fun `signing in to one of WeiAssist's providers makes WeiAssist the source again`() {
        val gw = AgentReducer.selectSource(base, ProviderSource.Gateway, null, null)
        val s = AgentReducer.reduce(gw, msg("login_done", "provider" to "deepseek")).state
        assertEquals(ProviderSource.WeiAssist, s.source)
        assertEquals("deepseek", s.providerId)
    }
}
