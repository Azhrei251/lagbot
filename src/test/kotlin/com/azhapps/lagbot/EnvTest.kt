package com.azhapps.lagbot

import com.azhapps.lagbot.config.AppConfig
import com.azhapps.lagbot.config.ConfigException
import com.azhapps.lagbot.config.DotEnv
import com.azhapps.lagbot.config.Env
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EnvTest {

    @Test
    fun `dotenv parses comments quotes and export`() {
        val parsed = DotEnv.parse(
            """
            # comment
            A=1
            export B="two words"
            C='x'
            EMPTY=
            """.trimIndent(),
        )
        assertEquals("1", parsed["A"])
        assertEquals("two words", parsed["B"])
        assertEquals("x", parsed["C"])
        assertEquals("", parsed["EMPTY"])
    }

    @Test
    fun `token is required`() {
        assertFailsWith<ConfigException> { AppConfig.from(Env(emptyMap())) }
    }

    @Test
    fun `slskd stays disabled without a url`() {
        assertNull(AppConfig.from(Env(mapOf("DISCORD_TOKEN" to "t"))).slskd)
    }

    @Test
    fun `slskd needs a downloads dir`() {
        assertFailsWith<ConfigException> {
            AppConfig.from(Env(mapOf("DISCORD_TOKEN" to "t", "SLSKD_URL" to "http://slskd:5030")))
        }
        val ok = AppConfig.from(
            Env(mapOf("DISCORD_TOKEN" to "t", "SLSKD_URL" to "http://slskd:5030", "SLSKD_DOWNLOADS_DIR" to "/dl")),
        )
        assertNotNull(ok.slskd)
    }
}
