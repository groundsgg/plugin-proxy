package gg.grounds.proxy.velocity.discord

import java.util.Properties
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DiscordTranslationsTest {
    @Test
    fun `every supported bundle contains the complete discord flow and identity placeholders`() {
        for (suffix in listOf("", "_de", "_es", "_fr")) {
            val bundle = Properties()
            javaClass
                .getResourceAsStream("/gg/grounds/proxy/messages$suffix.properties")!!
                .reader(Charsets.UTF_8)
                .use { bundle.load(it) }
            for (key in DiscordText.entries) assertTrue(
                bundle.containsKey(key.id),
                "${key.id} missing from $suffix",
            )
            assertTrue(bundle.getProperty(DiscordText.CONFIRM.id).contains("<player>"))
            assertTrue(bundle.getProperty(DiscordText.CONFIRM.id).contains("<discord>"))
            assertTrue(bundle.getProperty(DiscordText.CODE.id).contains("<code>"))
        }
    }
}
