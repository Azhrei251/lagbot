package com.azhapps.lagbot.player

enum class PlayPosition {
    NEXT, LAST;

    companion object {
        fun parse(input: String): PlayPosition = valueOf(input.uppercase().trim())
    }
}