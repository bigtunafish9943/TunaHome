package com.tunastream.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What someone may type for their Immich server, and where TunaHome then looks. */
class ImmichTest {
    @Test fun anAddressAtHome() {
        assertEquals("http://192.168.1.20:2283", Immich.candidates("192.168.1.20:2283").first())
        assertEquals("http://192.168.1.20:2283", Immich.candidates(" 192.168.1.20 ").first())
        assertEquals("http://nas:2283", Immich.candidates("NAS").first())
        assertEquals("http://nas.lan:2283", Immich.candidates("nas.lan").first())
        assertEquals("http://[fd00::1]:2283", Immich.candidates("[fd00::1]:2283").first())
    }

    @Test fun pastedFromABrowser() {
        assertEquals(listOf("http://192.168.1.20:2283"), Immich.candidates("http://192.168.1.20:2283/albums/abc?x=1#y"))
        assertEquals(listOf("https://photos.example.com"), Immich.candidates("https://photos.example.com/"))
    }

    @Test fun onTheInternetOnlySecurelyUnlessAsked() {
        assertEquals(listOf("https://photos.example.com"), Immich.candidates("photos.example.com"))
        assertEquals("http://photos.example.com", Immich.candidates("http://photos.example.com").first())
        // A Tailscale name with Immich's port
        assertTrue("http://nas.tail1.ts.net:2283" in Immich.candidates("nas.tail1.ts.net:2283"))
    }

    @Test fun notAnAddress() {
        for (typed in listOf("", "   ", "http://", "my server", "key@host")) {
            assertEquals(typed, emptyList<String>(), Immich.candidates(typed))
        }
    }

    @Test fun titles() {
        assertTrue(Immich.title("Lisbon", "2024-05-12T10:00:00.000Z").startsWith("Lisbon · "))
        assertEquals("Lisbon", Immich.title("Lisbon", ""))
        assertEquals("", Immich.title("", "not a date"))
    }
}
