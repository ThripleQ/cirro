package com.thripleq.cirro.core.net

import com.google.common.truth.Truth.assertThat
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import org.junit.Test

/** 开放平台 RSA_SHA256 签名的纯 JVM 判据测试。 */
class OpenApiCryptoTest {

    private fun keyPair() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Test
    fun sign_sortsParamsAndProducesVerifiableSignature() {
        val pair = keyPair()
        val key = OpenApiCrypto.decodePrivateKey(
            Base64.getEncoder().encodeToString(pair.private.encoded),
        )
        val params = linkedMapOf(
            "timestamp" to "1700000000000",
            "bizContent" to """{"keyword":"x","limit":30}""",
            "appId" to "a301010000000000aadb4e5a28b45a67",
            "signType" to "RSA_SHA256",
            "device" to """{"deviceType":"openapi","os":"ncmcli"}""",
            "accessToken" to "token+/=",
        )
        val sign = OpenApiCrypto.sign(params, key)
        val expectedBase = params.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }

        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(pair.public)
        verifier.update(expectedBase.toByteArray(Charsets.UTF_8))
        assertThat(verifier.verify(Base64.getDecoder().decode(sign))).isTrue()
    }

    @Test
    fun sign_isIndependentOfMapIterationOrder() {
        val pair = keyPair()
        val key = OpenApiCrypto.decodePrivateKey(
            Base64.getEncoder().encodeToString(pair.private.encoded),
        )
        val a = mapOf("b" to "2", "a" to "1")
        val b = linkedMapOf("a" to "1", "b" to "2")
        // RSA PKCS#1 v1.5 对同一输入是确定性的。
        assertThat(OpenApiCrypto.sign(a, key)).isEqualTo(OpenApiCrypto.sign(b, key))
    }

    @Test
    fun decodePrivateKey_acceptsPemWrappedKey() {
        val pair = keyPair()
        val b64 = Base64.getEncoder().encodeToString(pair.private.encoded)
        val pem = buildString {
            appendLine("-----BEGIN PRIVATE KEY-----")
            b64.chunked(64).forEach { appendLine(it) }
            appendLine("-----END PRIVATE KEY-----")
        }
        assertThat(OpenApiCrypto.isValidPrivateKey(pem)).isTrue()
        assertThat(OpenApiCrypto.isValidPrivateKey("not a key")).isFalse()
    }
}
