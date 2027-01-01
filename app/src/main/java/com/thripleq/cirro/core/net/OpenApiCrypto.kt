package com.thripleq.cirro.core.net

import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * 开放平台 OpenAPI 的 RSA_SHA256 签名工具（与 Kanade / ncm-cli 的公共参数算法一致）。
 *
 * 签名串：除 `sign` 外所有参数按 key 的 ASCII 升序拼成 `k=v&k=v...`（值不做 URL 编码），
 * 用 RSA 私钥做 SHA256withRSA（PKCS#1 v1.5）后 Base64。
 */
object OpenApiCrypto {

    /** 解析开放平台控制台给的私钥：兼容裸 base64 DER 与 PEM 文本。 */
    fun decodePrivateKey(raw: String): PrivateKey {
        val text = raw.trim()
        val base64 = if (text.contains("-----BEGIN")) {
            text.lineSequence()
                .filterNot { it.trim().startsWith("-----") }
                .joinToString("")
                .filterNot { it.isWhitespace() }
        } else {
            text.filterNot { it.isWhitespace() }
        }
        val der = Base64.getDecoder().decode(base64)
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    fun isValidPrivateKey(raw: String): Boolean =
        runCatching { decodePrivateKey(raw) }.isSuccess

    fun sign(params: Map<String, String>, privateKey: PrivateKey): String {
        val base = params.toSortedMap().entries
            .joinToString("&") { "${it.key}=${it.value}" }
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(base.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(signer.sign())
    }
}
