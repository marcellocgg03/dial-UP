package dev.t2u.renderer

// The registry's check of an SSDP LOCATION against the datagram's sender. GPL-3.0-only.

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LocationProblemTest {
    private fun from(address: String) = InetSocketAddress(InetAddress.getByName(address), 1900)

    @Test
    @DisplayName("a LOCATION on the sender's own private IPv4 address is accepted")
    fun ownIpv4() {
        assertNull(locationProblem("http://192.168.1.20:1400/xml/device_description.xml", from("192.168.1.20")))
        assertNull(locationProblem("http://10.0.0.7:49152/desc.xml", from("10.0.0.7")))
        assertNull(locationProblem("http://172.16.4.2/desc.xml", from("172.16.4.2")))
    }

    @Test
    @DisplayName("a LOCATION on the sender's own private IPv6 literal is accepted")
    fun ownIpv6() {
        assertNull(locationProblem("http://[fd00::5]:1400/desc.xml", from("fd00::5")))
        assertNull(locationProblem("http://[fe80::1]:1400/desc.xml", from("fe80::1")))
    }

    @Test
    @DisplayName("a LOCATION that is not a URL is refused")
    fun notAUrl() {
        assertEquals("location is not a URL", locationProblem("not a url", from("192.168.1.20")))
        assertEquals("location is not a URL", locationProblem("", from("192.168.1.20")))
        assertEquals("location is not a URL", locationProblem("ftp://192.168.1.20/desc.xml", from("192.168.1.20")))
    }

    @Test
    @DisplayName("a LOCATION that names a host instead of an address is refused, and the name is not looked up")
    fun nameIsRefused() {
        assertEquals("location host is not an IP address", locationProblem("http://speaker.local:1400/desc.xml", from("192.168.1.20")))
        assertEquals("location host is not an IP address", locationProblem("http://localhost:1400/desc.xml", from("127.0.0.1")))
        assertEquals("location host is not an IP address", locationProblem("http://192.168.1/desc.xml", from("192.168.1.20")))
    }

    @Test
    @DisplayName("a LOCATION on another host than the sender is refused")
    fun differsFromSender() {
        assertEquals("location host differs from the sender", locationProblem("http://192.168.1.21:1400/desc.xml", from("192.168.1.20")))
        assertEquals("location host differs from the sender", locationProblem("http://[fd00::6]:1400/desc.xml", from("fd00::5")))
        assertEquals("location host differs from the sender", locationProblem("http://192.168.1.20:1400/desc.xml", from("fd00::5")))
    }

    @Test
    @DisplayName("a LOCATION on the sender's own address is refused when that address is not a private LAN one")
    fun notPrivate() {
        // 203.0.113.0/24 is the documentation range: routable-looking, not private
        assertEquals("location is not a private LAN address", locationProblem("http://203.0.113.9/desc.xml", from("203.0.113.9")))
    }

    @Test
    @DisplayName("a datagram with no resolved source address is refused")
    fun noSourceAddress() {
        val unresolved = InetSocketAddress.createUnresolved("speaker.example", 1900)
        assertEquals("no source address", locationProblem("http://192.168.1.20:1400/desc.xml", unresolved))
    }
}
