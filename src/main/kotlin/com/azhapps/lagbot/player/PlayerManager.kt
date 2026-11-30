package com.azhapps.lagbot.player

import java.util.concurrent.ConcurrentHashMap

class PlayerManager(private val factory: (guildId: Long) -> GuildPlayer) {
    private val players = ConcurrentHashMap<Long, GuildPlayer>()

    fun get(guildId: Long): GuildPlayer = players.computeIfAbsent(guildId, factory)

    fun find(guildId: Long): GuildPlayer? = players[guildId]

    suspend fun shutdown() {
        players.values.forEach { it.shutdown() }
    }
}
