package com.kruxsys.klex.emby

import org.json.JSONObject
import org.json.JSONTokener

/** Sanitised replies from the Emby rig (4.10.3.0), `service/test/emby/capture-fixtures.mjs`. */
internal object EmbyTestFixtures {
    fun any(name: String): Any =
        JSONTokener(javaClass.classLoader!!.getResourceAsStream("emby/$name.json")?.bufferedReader()?.readText() ?: error("missing $name")).nextValue()

    fun obj(name: String) = any(name) as JSONObject
}
