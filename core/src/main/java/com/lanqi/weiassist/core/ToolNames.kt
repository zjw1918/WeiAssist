package com.lanqi.weiassist.core

/**
 * How the app's tools are named to the model: [NATIVE] + name for what the app itself does on Android
 * (native_web_fetch, native_tap…), so the model and the logs tell them from a core's own tools and from bash, which
 * runs in Termux and has no prefix. Inside the app a tool goes by its [bare] name, as in chats saved before the prefix.
 */
object ToolNames {
    const val NATIVE = "native_"

    /** [name] without the prefix; a core's own tool's name as it is. */
    fun bare(name: String): String = name.removePrefix(NATIVE)
}
