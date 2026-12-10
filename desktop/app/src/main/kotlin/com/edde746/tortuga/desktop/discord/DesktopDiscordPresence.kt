package com.edde746.tortuga.desktop.discord

import com.edde746.desktop.discord.DiscordMessages
import com.edde746.desktop.discord.DiscordPresence
import com.edde746.desktop.discord.discordEndpoints
import com.edde746.desktop.discord.openDiscordPipe
import com.edde746.tortuga.presentation.player.DiscordActivity
import com.edde746.tortuga.presentation.player.DiscordPresenceHost
import com.edde746.tortuga.presentation.player.DiscordRpc

/**
 * Discord's Rich Presence on Windows and Linux ([DiscordPresenceHost]): the platform library's [DiscordPresence] keeps
 * the connection to the Discord app; what it says is [DiscordRpc]'s, as the Discord application [applicationId].
 */
internal class DesktopDiscordPresence(windows: Boolean, applicationId: String) : DiscordPresenceHost, AutoCloseable {
    private val presence = DiscordPresence(
        messages = object : DiscordMessages<DiscordActivity> {
            override fun handshake() = DiscordRpc.handshake(applicationId)

            override fun setActivity(activity: DiscordActivity?, pid: Long, nonce: String) = DiscordRpc.setActivity(activity, pid, nonce)

            override fun isReady(payload: String) = DiscordRpc.isReady(payload)

            override fun errorOf(payload: String) = DiscordRpc.errorOf(payload)
        },
        open = discordEndpoints(windows, System.getenv()).let { endpoints -> { openDiscordPipe(windows, endpoints) } },
    )

    override fun publish(activity: DiscordActivity?) = presence.publish(activity)

    override fun close() = presence.close()
}
