package com.lanqi.weiassist.agent

import com.lanqi.weiassist.workspace.Pane
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which agents are started again after the phone ended Termux. */
class ReviveTest {
    private fun pane(id: String, more: String = "", type: String = "claude", state: String = "working", resume: String = """["--resume","x"]""") =
        Pane.parse(JSONObject("""{"id":"$id","name":"$id","type":"$type","state":"$state","resume":$resume$more}"""))

    @Test fun onlyThoseAtWorkThatCanGoOn() {
        val panes = listOf(
            pane("works"),
            pane("done", state = "done"),
            pane("asks", state = "blocked"),
            pane("asleep", ""","asleep":true"""),
            pane("ended", ""","stopped":true"""),
            pane("failed", ""","exited":true"""),
            pane("shell", type = "shell"),
            pane("new", resume = "[]"),
            Pane.parse(JSONObject("""{"id":"silent","type":"claude","state":"working"}""")),
        )
        assertEquals(listOf("works"), Workspaces.atWork(panes).map { it.id })
    }
}
