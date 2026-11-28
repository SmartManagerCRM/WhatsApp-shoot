package com.smartmanager.whatsappshoot.license

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Offline verification of a certificate issued by the SmartManager License Hub (docs/HUB_CERTIFICATES.md).
 *
 * ADDITIVE: this is a second way to be licensed. Legacy `WSS1` licenses are verified by [LicenseVerifier] exactly as before and always win.
 * Pure JVM, no dependencies, holds only PUBLIC keys. The app needs no INTERNET permission for this: the owner issues the certificate in the Hub
 * for the activation request code (`WSR1…`) the app already shows, and the customer pastes it like any other license.
 */
class HubCertificateVerifier(private val publicKeysByKid: Map<String, ByteArray>) {

    data class Cert(
        val licenseId: String, val productId: String, val deviceId: String, val type: String,
        val issuedAt: Long, val endsAt: Long?, val validUntil: Long?, val revision: Int,
    ) {
        val isLifetime get() = type == "lifetime"
        /** Last second this certificate is usable: null = never ends (lifetime). */
        val usableUntil: Long? get() = if (isLifetime) null else (validUntil ?: endsAt)
    }

    sealed class Result {
        data class Valid(val cert: Cert) : Result()
        data class Invalid(val error: LicenseError) : Result()
    }

    val configured: Boolean get() = publicKeysByKid.isNotEmpty()

    fun verify(token: String, installPublicKeyX509: ByteArray?): Result {
        val parts = token.filter { !it.isWhitespace() }.split('.')
        if (parts.size != 3) return Result.Invalid(LicenseError.MALFORMED)
        val header: Map<String, Any?>; val payload: Map<String, Any?>; val sig: ByteArray
        try {
            header = FlatJson.parse(String(B64.decode(parts[0]), Charsets.UTF_8))
            payload = FlatJson.parse(String(B64.decode(parts[1]), Charsets.UTF_8))
            sig = B64.decode(parts[2])
        } catch (e: Exception) { return Result.Invalid(LicenseError.MALFORMED) }

        if (header["alg"] != "ES256") return Result.Invalid(LicenseError.BAD_SIGNATURE) // never accept another algorithm
        val spki = publicKeysByKid[header["kid"] as? String] ?: return Result.Invalid(LicenseError.BAD_SIGNATURE)
        if (!verifyEs256(spki, "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII), sig)) return Result.Invalid(LicenseError.BAD_SIGNATURE)

        val cert = try {
            Cert(
                licenseId = payload["lid"] as String, productId = payload["pid"] as String, deviceId = payload["did"] as String,
                type = payload["type"] as String, issuedAt = (payload["iat"] as Number).toLong(),
                endsAt = (payload["exp"] as? Number)?.toLong(), validUntil = (payload["valid_until"] as? Number)?.toLong(),
                revision = (payload["rev"] as? Number)?.toInt() ?: 1,
            )
        } catch (e: Exception) { return Result.Invalid(LicenseError.MALFORMED) }

        if (cert.productId != LicenseFormat.PRODUCT_ID) return Result.Invalid(LicenseError.WRONG_PRODUCT)
        if (cert.isLifetime && (cert.endsAt != null || cert.validUntil != null)) return Result.Invalid(LicenseError.MALFORMED)
        if (!cert.isLifetime && cert.usableUntil == null) return Result.Invalid(LicenseError.MALFORMED)
        if (installPublicKeyX509 == null) return Result.Invalid(LicenseError.INSTALL_KEY_UNAVAILABLE)
        if (!MessageDigest.isEqual(cert.deviceId.toByteArray(), deviceIdOf(installPublicKeyX509).toByteArray())) return Result.Invalid(LicenseError.WRONG_INSTALLATION)
        return Result.Valid(cert)
    }

    companion object {
        /** `eyJ…` header: three dot-separated parts that are not one of this app's own token families. */
        fun looksLikeCertificate(token: String): Boolean {
            val t = token.filter { !it.isWhitespace() }
            if (t.startsWith("${LicenseFormat.TOKEN_PREFIX}.") || t.startsWith("${LicenseFormat.CONTROL_PREFIX}.")) return false
            return t.split('.').size == 3
        }

        /** Same derivation as the Hub: first 32 hex chars of SHA-256(installation public key, X.509 DER). */
        fun deviceIdOf(x509: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(x509).joinToString("") { "%02x".format(it) }.take(32)

        /** Hub signatures are raw r||s (64 bytes); the JDK/Android verifier wants ASN.1 DER. */
        internal fun rawToDer(raw: ByteArray): ByteArray? {
            if (raw.size != 64) return null
            fun int(off: Int): ByteArray {
                var i = off; while (i < off + 31 && raw[i] == 0.toByte()) i++
                var v = raw.copyOfRange(i, off + 32)
                if (v[0] < 0) v = byteArrayOf(0) + v
                return byteArrayOf(0x02, v.size.toByte()) + v
            }
            val body = int(0) + int(32)
            return byteArrayOf(0x30, body.size.toByte()) + body
        }

        private fun verifyEs256(spki: ByteArray, data: ByteArray, rawSig: ByteArray): Boolean = try {
            val der = rawToDer(rawSig) ?: return false
            Signature.getInstance(LicenseFormat.SIGNATURE_ALGORITHM).run {
                initVerify(KeyFactory.getInstance(LicenseFormat.KEY_ALGORITHM).generatePublic(X509EncodedKeySpec(spki)))
                update(data); verify(der)
            }
        } catch (e: Exception) { false }

        /** `kid=spkiBase64,kid2=spkiBase64` (as written in hub-public-keys.txt / WSS_HUB_PUBLIC_KEYS). Blank or malformed entries are ignored. */
        fun parseKeyList(text: String): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            for (entry in text.split(',', '\n', ';')) {
                val e = entry.trim()
                if (e.isEmpty() || e.startsWith("#") || !e.contains('=')) continue
                val kid = e.substringBefore('=').trim(); val b64 = e.substringAfter('=').trim()
                val der = try { Base64.getMimeDecoder().decode(b64) } catch (x: Exception) { continue }
                if (kid.isNotEmpty() && LicenseFormat.parseP256PublicKey(der) != null) out[kid] = der
            }
            return out
        }
    }

    private object B64 {
        private val dec = Base64.getUrlDecoder()
        fun decode(s: String): ByteArray = dec.decode(s)
    }
}

/** Minimal parser for the flat JSON objects the Hub emits (strings, numbers, booleans, null). Rejects nesting. No dependency needed. */
internal object FlatJson {
    fun parse(text: String): Map<String, Any?> {
        var i = 0
        fun ws() { while (i < text.length && text[i].isWhitespace()) i++ }
        fun expect(c: Char) { ws(); require(i < text.length && text[i] == c) { "expected $c" }; i++ }
        fun string(): String {
            expect('"'); val sb = StringBuilder()
            while (true) {
                require(i < text.length) { "unterminated string" }
                val c = text[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> { val n = text[i++]; when (n) { '"', '\\', '/' -> sb.append(n); 'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                        'u' -> { sb.append(text.substring(i, i + 4).toInt(16).toChar()); i += 4 }; else -> error("bad escape") } }
                    else -> sb.append(c)
                }
            }
        }
        val out = LinkedHashMap<String, Any?>()
        expect('{'); ws()
        if (i < text.length && text[i] == '}') { i++; return out }
        while (true) {
            val k = string(); expect(':'); ws()
            require(i < text.length) { "eof" }
            val v: Any? = when {
                text[i] == '"' -> string()
                text.startsWith("true", i) -> { i += 4; true }
                text.startsWith("false", i) -> { i += 5; false }
                text.startsWith("null", i) -> { i += 4; null }
                text[i] == '-' || text[i].isDigit() -> { val s = i; while (i < text.length && (text[i].isDigit() || text[i] in "+-.eE")) i++; val n = text.substring(s, i); n.toLongOrNull() ?: n.toDouble() }
                else -> error("unsupported value (nesting is not allowed)")
            }
            require(out.put(k, v) == null) { "duplicate key" }
            ws()
            if (i < text.length && text[i] == ',') { i++; continue }
            expect('}'); ws(); require(i == text.length) { "trailing data" }
            return out
        }
    }
}
