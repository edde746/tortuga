package com.edde746.tortuga.desktop.discord

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class DiscordEndpointsTest {
    /**
     * The Flatpak's sandbox reaches every socket the platform library's Discord presence tries under the runtime folder
     * (`discord-ipc-0` to `-9` in it and in the folders of Flatpak Discord, Flatpak Discord Canary, Snap Discord and
     * Flatpak Vesktop): its manifest shares each.
     */
    @Test
    fun theFlatpakSharesEveryEndpointUnderTheRuntimeFolder() {
        val manifest = Json.parseToJsonElement(Path.of("packaging/linux/com.edde746.tortuga.json").toFile().readText()).jsonObject
        val shared = manifest.getValue("finish-args").jsonArray.map { it.jsonPrimitive.content }
            .filter { it.startsWith("--filesystem=xdg-run/") }
            .map { "/run/user/1000/" + it.removePrefix("--filesystem=xdg-run/").substringBefore(':') }
        val folders = listOf("", "app/com.discordapp.Discord/", "app/com.discordapp.DiscordCanary/", "snap.discord/", ".flatpak/dev.vencord.Vesktop/xdg-run/")
        val endpoints = folders.flatMap { folder -> (0 until 10).map { "/run/user/1000/${folder}discord-ipc-$it" } }
        val unreachable = endpoints.filter { endpoint -> shared.none { endpoint == it || endpoint.startsWith("$it/") } }
        assertEquals(emptyList<String>(), unreachable)
    }
}
