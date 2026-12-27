package com.pubfuse.streamkit.demo

import org.junit.Assert.*
import org.junit.Test

class RoomLinkTest {
    private val signal = "wss%3A%2F%2Fmedia.pubfuse.com%2Fapi%2Fstreamkit%2Fv1%2Frtc"

    @Test fun readsWebAndAppLinks() {
        for (start in listOf("https://streamkit.pubfuse.com/join?utm_source=mcp", "streamkitdemo://join")) {
            val link = RoomLink.parse(" $start#m=host&r=live-1&t=a.b-c&u=$signal ")!!
            assertEquals(RoomLink("wss://media.pubfuse.com/api/streamkit/v1/rtc", "a.b-c", "live-1", "host"), link)
            assertTrue(link.canPublish)
        }
    }

    @Test fun refusesOtherServersAndBrokenLinks() {
        for (bad in listOf("", "https://streamkit.pubfuse.com/join", "x#t=a", "x#u=$signal", "x#t=a&u=%zz",
            "x#t=a&u=wss%3A%2F%2Fevil.com%2Frtc", "x#t=a&u=wss%3A%2F%2Fevilpubfuse.com", "x#t=a&u=wss%3A%2F%2Fpubfuse.com.evil.com", "x#t=a&u=ws%3A%2F%2Fmedia.pubfuse.com"))
            assertNull(bad, RoomLink.parse(bad))
    }
}
