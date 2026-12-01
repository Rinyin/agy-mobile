package com.agymobile

import com.agymobile.data.remote.PairingUriParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingUriParserTest {

    @Test
    fun `parses valid pairing URI with encoded URL and token`() {
        val raw = "agybridge://v1/pair?name=ubuntu-dev-01&url=http%3A%2F%2F100.64.0.10%3A8787%2F&token=tok_abc_123456"
        val result = PairingUriParser.parse(raw)

        assertTrue(result.isSuccess)
        val payload = result.getOrThrow()
        assertEquals("ubuntu-dev-01", payload.name)
        assertEquals("http://100.64.0.10:8787", payload.baseUrl)
        assertEquals("tok_abc_123456", payload.token)
    }

    @Test
    fun `defaults server name to host when name param is omitted`() {
        val raw = "agybridge://v1/pair?url=https%3A%2F%2Fdevbox.tailnet.ts.net%3A8443&token=secret999"
        val payload = PairingUriParser.parse(raw).getOrThrow()

        assertEquals("devbox.tailnet.ts.net", payload.name)
        assertEquals("https://devbox.tailnet.ts.net:8443", payload.baseUrl)
        assertEquals("secret999", payload.token)
    }

    @Test
    fun `rejects invalid scheme, version, path, or missing required fields`() {
        assertTrue(PairingUriParser.parse("https://v1/pair?url=http://100.64.0.1:8787&token=abc").isFailure)
        assertTrue(PairingUriParser.parse("agybridge://v2/pair?url=http://100.64.0.1:8787&token=abc").isFailure)
        assertTrue(PairingUriParser.parse("agybridge://v1/other?url=http://100.64.0.1:8787&token=abc").isFailure)
        assertTrue(PairingUriParser.parse("agybridge://v1/pair?name=box&token=abc").isFailure)
        assertTrue(PairingUriParser.parse("agybridge://v1/pair?name=box&url=http://100.64.0.1:8787").isFailure)
        assertTrue(PairingUriParser.parse("agybridge://v1/pair?url=file:///etc/passwd&token=abc").isFailure)
        assertTrue(PairingUriParser.parse("agybridge://v1/pair?url=http://user:pass@100.64.0.1:8787&token=abc").isFailure)
    }

    @Test
    fun `normalizes manual base URLs`() {
        assertEquals("http://100.64.0.10:8787", PairingUriParser.normalizeBaseUrl("100.64.0.10:8787/").getOrThrow())
        assertEquals("https://box.ts.net", PairingUriParser.normalizeBaseUrl("https://box.ts.net///").getOrThrow())
        assertTrue(PairingUriParser.normalizeBaseUrl("").isFailure)
    }

    @Test
    fun `identifies Tailscale CGNAT and RFC1918 private hosts accurately`() {
        assertTrue(PairingUriParser.isPrivateOrMeshHost("100.64.0.10"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("100.127.255.254"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("10.0.78.7"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("172.16.0.5"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("192.168.1.42"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("127.0.0.1"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("ubuntu-dev.tail1234.ts.net"))

        assertFalse(PairingUriParser.isPrivateOrMeshHost("100.63.255.254"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("100.128.0.1"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("8.8.8.8"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("example.com"))
    }
}
