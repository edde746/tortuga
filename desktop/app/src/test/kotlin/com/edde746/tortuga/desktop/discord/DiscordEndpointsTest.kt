package com.edde746.tortuga.desktop.discord

import com.edde746.desktop.discord.discordEndpoints
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class DiscordEndpointsTest {
    /** The Flatpak's sandbox reaches every socket the app tries under the runtime folder: its manifest shares each. */
    @Test
    fun theFlatpakSharesEveryEndpointUnderTheRuntimeFolder() {
        val manifest = Json.parseToJsonElement(Path.of("packaging/linux/com.edde746.tortuga.json").toFile().readText()).jsonObject
        val shared = manifest.getValue("finish-args").jsonArray.map { it.jsonPrimitive.content }
            .filter { it.startsWith("--filesystem=xdg-run/") }
            .map { "/run/user/1000/" + it.removePrefix("--filesystem=xdg-run/").substringBefore(':') }
        val unreachable = discordEndpoints(windows = false, env = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000"))
            .filter { endpoint -> shared.none { endpoint == it || endpoint.startsWith("$it/") } }
        assertEquals(emptyList<String>(), unreachable)
    }
}
