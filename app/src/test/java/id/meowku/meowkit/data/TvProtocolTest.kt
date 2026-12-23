package id.meowku.meowkit.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvProtocolTest {

    @Test
    fun hpkeSealOpenRoundTrip() {
        val (serverPriv, serverPub) = TvProtocol.newKeyPairRaw()
        val aad = "req-id|GET|/api/templates?_tv=2|pub.id".toByteArray(Charsets.UTF_8)
        val msg = "{\"items\":[1,2,3]}".toByteArray(Charsets.UTF_8)
        val sealed = TvProtocol.hpkeSeal(serverPub, aad, msg)
        // 65 byte kunci ephemeral + ciphertext + tag 16 byte.
        assertTrue(sealed.size > 65)
        val encPub = sealed.copyOfRange(0, 65)
        val ct = sealed.copyOfRange(65, sealed.size)
        val opened = TvProtocol.hpkeOpen(encPub, aad, ct, serverPriv, serverPub)
        assertArrayEquals(msg, opened)
    }

    @Test
    fun hpkeOpenRejectsWrongAad() {
        val (serverPriv, serverPub) = TvProtocol.newKeyPairRaw()
        val aad = "req-id|GET|/api/t/34|pub.id".toByteArray(Charsets.UTF_8)
        val msg = "{\"id\":34}".toByteArray(Charsets.UTF_8)
        val sealed = TvProtocol.hpkeSeal(serverPub, aad, msg)
        val encPub = sealed.copyOfRange(0, 65)
        val ct = sealed.copyOfRange(65, sealed.size)
        val wrongAad = "req-id|GET|/api/t/35|pub.id".toByteArray(Charsets.UTF_8)
        val failed = runCatching {
            TvProtocol.hpkeOpen(encPub, wrongAad, ct, serverPriv, serverPub)
        }.isFailure
        assertTrue(failed)
    }

    @Test
    fun hpkeOpenRejectsWrongRecipientKey() {
        val (serverPriv, serverPub) = TvProtocol.newKeyPairRaw()
        val (otherPriv, otherPub) = TvProtocol.newKeyPairRaw()
        val aad = "req-id|GET|/api/t/34|pub.id".toByteArray(Charsets.UTF_8)
        val msg = "{\"id\":34}".toByteArray(Charsets.UTF_8)
        val sealed = TvProtocol.hpkeSeal(serverPub, aad, msg)
        val encPub = sealed.copyOfRange(0, 65)
        val ct = sealed.copyOfRange(65, sealed.size)
        val failed = runCatching {
            TvProtocol.hpkeOpen(encPub, aad, ct, otherPriv, otherPub)
        }.isFailure
        assertTrue(failed)
        // Kunci yang benar tetap berhasil.
        assertArrayEquals(
            msg,
            TvProtocol.hpkeOpen(encPub, aad, ct, serverPriv, serverPub)
        )
    }
}
