package com.aquacooling.tua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneLinkTest {
    @Test
    fun normalizesABareAddressToThePiPort() {
        assertEquals("https://192.168.1.20:8741", Origins.normalize("192.168.1.20"))
        assertEquals("https://192.168.1.20:8741", Origins.normalize("https://192.168.1.20"))
        assertEquals("https://192.168.1.20:8741", Origins.normalize("https://192.168.1.20:8741/rms"))
        assertEquals("http://192.168.1.20:8741", Origins.normalize("http://192.168.1.20"))
        assertEquals("https://192.168.1.20:8443", Origins.normalize("192.168.1.20:8443"))
        assertEquals("https://example.com", Origins.normalize("https://example.com:443"))
        assertEquals("https://tua.local:8741", Origins.normalize("tua.local"))
    }

    @Test
    fun rejectsAddressesThatAreNotAHost() {
        assertNull(Origins.normalize(""))
        assertNull(Origins.normalize("   "))
        assertNull(Origins.normalize("ftp://192.168.1.20"))
        assertNull(Origins.normalize("https://user:secret@192.168.1.20"))
        assertNull(Origins.normalize("not a host"))
    }

    @Test
    fun shortLabelHidesTheDefaultPort() {
        assertEquals("192.168.1.20", Origins.shortLabel("https://192.168.1.20:8741"))
        assertEquals("192.168.1.20:8443", Origins.shortLabel("https://192.168.1.20:8443"))
    }

    @Test
    fun readsTheDiscoveryPayload() {
        val named = Identity.read("""{"app":"tua","name":"Gate bench"}""", null)
        assertEquals("Gate bench", named?.name)
        val swapped = Identity.read("""{"name":"Workbench","app":"tua"}""", null)
        assertEquals("Workbench", swapped?.name)
        assertNull(Identity.read("""{"app":"other"}""", null))
        assertEquals("TUA", Identity.read("", "1")?.name)
        assertNull(Identity.read("""{"app":"other"}""", "1"))
        assertEquals("A \"quote\"", Identity.read("""{"app":"tua","name":"A \"quote\""}""", null)?.name)
        assertEquals("TUA", Identity.pageName("<span class=\"brand-mark\">TUA</span>")?.name)
        assertNull(Identity.pageName("<title>Other</title>"))
    }

    @Test
    fun listsTheOtherAddressesOnAHomeNetwork() {
        val hosts = LanMath.hosts("192.168.1.20", 24)
        assertEquals(253, hosts.size)
        assertEquals(true, hosts.contains("192.168.1.1"))
        assertEquals(true, hosts.contains("192.168.1.254"))
        assertEquals(false, hosts.contains("192.168.1.20"))
        assertEquals(false, hosts.contains("192.168.1.0"))
        assertEquals(false, hosts.contains("192.168.1.255"))
        assertEquals(emptyList<String>(), LanMath.hosts("10.1.2.3", 16))
        assertEquals(24, LanMath.scanPrefix(16))
        val office = LanMath.hosts("10.175.19.50", LanMath.scanPrefix(16))
        assertEquals(true, office.contains("10.175.19.87"))
        assertEquals(false, office.contains("10.175.20.87"))
        assertEquals(listOf("10.0.0.6"), LanMath.hosts("10.0.0.5", 30))
    }
}
