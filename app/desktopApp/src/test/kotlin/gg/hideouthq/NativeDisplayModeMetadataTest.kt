package gg.hideouthq

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Skiko falls back to software rendering on a PC where Direct3D 12 and OpenGL both fail, and its software renderers ask
 * for the display's refresh rate before every frame. awt_Win32GraphicsDevice.cpp answers with a DisplayMode it builds
 * through JNI, so a native image missing that constructor throws on the AWT thread and the window never draws.
 */
class NativeDisplayModeMetadataTest {
    private val windows: JsonObject = checkNotNull(
        javaClass.getResource("/META-INF/native-image/gg.hideouthq/windows/reachability-metadata.json"),
    ).readText().let { Json.parseToJsonElement(it).jsonObject }

    private fun jniMethods(type: String): Set<String> = windows.getValue("reflection").jsonArray.map { it.jsonObject }
        .filter { (it["type"] as? JsonPrimitive)?.content == type && it["jniAccessible"]?.jsonPrimitive?.booleanOrNull == true }
        .flatMap { it["methods"]?.jsonArray.orEmpty() }
        .map { method ->
            val parameters = method.jsonObject.getValue("parameterTypes").jsonArray.joinToString(",") { it.jsonPrimitive.content }
            "${method.jsonObject.getValue("name").jsonPrimitive.content}($parameters)"
        }.toSet()

    @Test
    fun aSoftwareRenderedWindowCanReadTheDisplaysRefreshRate() {
        assertEquals(setOf("<init>(int,int,int,int)"), jniMethods("java.awt.DisplayMode"))
    }
}
