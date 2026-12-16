package com.tapuseai.adb

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

interface AdbKeyStorage {
    fun loadKeyPairData(): Pair<String, String>?
    fun saveKeyPairData(privateKeyBase64: String, certBase64: String)
    fun clear()
    fun getString(key: String): String? = null
    fun putString(key: String, value: String?) {}
}

class EncryptedAdbKeyStorage(context: Context) : AdbKeyStorage {

    private val prefs: SharedPreferences = getOrCreatePrefs(context.applicationContext)

    override fun loadKeyPairData(): Pair<String, String>? {
        val priv = prefs.getString(KEY_PRIVATE_KEY, null)
        val cert = prefs.getString(KEY_CERTIFICATE, null)
        if (priv.isNullOrBlank() || cert.isNullOrBlank()) return null
        return priv to cert
    }

    override fun saveKeyPairData(privateKeyBase64: String, certBase64: String) {
        prefs.edit()
            .putString(KEY_PRIVATE_KEY, privateKeyBase64)
            .putString(KEY_CERTIFICATE, certBase64)
            .apply()
    }

    override fun clear() {
        prefs.edit()
            .remove(KEY_PRIVATE_KEY)
            .remove(KEY_CERTIFICATE)
            .apply()
    }

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    companion object {
        private const val PREFS_NAME = "tapuseai_adb_keystore"
        private const val PREFS_NAME_FALLBACK = "tapuseai_adb_keystore_fallback"
        private const val KEY_PRIVATE_KEY = "adb_rsa_private_key_pkcs8"
        private const val KEY_CERTIFICATE = "adb_x509_certificate"

        @Volatile
        private var cachedPrefs: SharedPreferences? = null

        private fun getOrCreatePrefs(appContext: Context): SharedPreferences {
            cachedPrefs?.let { return it }
            synchronized(this) {
                cachedPrefs?.let { return it }
                val created = try {
                    val masterKey = MasterKey.Builder(appContext)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                    EncryptedSharedPreferences.create(
                        appContext,
                        PREFS_NAME,
                        masterKey,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                    )
                } catch (_: Exception) {
                    appContext.getSharedPreferences(PREFS_NAME_FALLBACK, Context.MODE_PRIVATE)
                }
                cachedPrefs = created
                return created
            }
        }
    }
}

class InMemoryAdbKeyStorage : AdbKeyStorage {
    private var keyPair: Pair<String, String>? = null
    private val extraStrings = mutableMapOf<String, String>()

    @Synchronized
    override fun loadKeyPairData(): Pair<String, String>? = keyPair

    @Synchronized
    override fun saveKeyPairData(privateKeyBase64: String, certBase64: String) {
        keyPair = privateKeyBase64 to certBase64
    }

    @Synchronized
    override fun clear() {
        keyPair = null
        extraStrings.clear()
    }

    @Synchronized
    override fun getString(key: String): String? = extraStrings[key]

    @Synchronized
    override fun putString(key: String, value: String?) {
        if (value == null) extraStrings.remove(key) else extraStrings[key] = value
    }
}

data class AdbIdentity(
    val privateKey: RSAPrivateKey,
    val publicKey: RSAPublicKey,
    val certificate: X509Certificate,
    val adbPublicKeyLine: String
)

class AdbKeyManager(
    private val storage: AdbKeyStorage,
    private val comment: String = DEFAULT_COMMENT,
    private val secureRandom: SecureRandom = SecureRandom()
) {

    @Volatile
    private var cachedIdentity: AdbIdentity? = null

    fun hasPersistedIdentity(): Boolean = storage.loadKeyPairData() != null

    @Synchronized
    fun clearIdentity() {
        cachedIdentity = null
        storage.clear()
    }

    @Synchronized
    fun getOrCreateIdentity(): AdbIdentity {
        cachedIdentity?.let { return it }

        storage.loadKeyPairData()?.let { (privB64, certB64) ->
            val loaded = runCatching { decodeIdentity(privB64, certB64) }.getOrNull()
            if (loaded != null) {
                cachedIdentity = loaded
                return loaded
            }
        }

        val generated = generateIdentity()
        val encoder = Base64.getEncoder()
        storage.saveKeyPairData(
            privateKeyBase64 = encoder.encodeToString(generated.privateKey.encoded),
            certBase64 = encoder.encodeToString(generated.certificate.encoded)
        )
        cachedIdentity = generated
        return generated
    }

    // adbd uses ephemeral self-signed server certificates authenticated via SPAKE2+EKM (pairing)
    // and client-certificate matching in /data/misc/adb/adb_keys (connect), without CA anchoring.
    @SuppressLint("CustomX509TrustManager")
    fun createSslContext(identity: AdbIdentity): SSLContext {
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                if (keyType == null ||
                    keyType.equals("RSA", ignoreCase = true) ||
                    keyType.startsWith("RSA_", ignoreCase = true)
                ) arrayOf(KEY_ALIAS) else emptyArray()

            override fun chooseClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String? = chooseRsaAlias(keyTypes)

            override fun chooseEngineClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String? = chooseRsaAlias(keyTypes)

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                emptyArray()

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String? = null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == KEY_ALIAS) arrayOf(identity.certificate) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == KEY_ALIAS) identity.privateKey else null

            private fun chooseRsaAlias(keyTypes: Array<out String>?): String? {
                if (keyTypes == null || keyTypes.isEmpty()) return KEY_ALIAS
                return if (keyTypes.any {
                        it.equals("RSA", ignoreCase = true) || it.startsWith("RSA_", ignoreCase = true)
                    }
                ) KEY_ALIAS else null
            }
        }

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty() || authType.isNullOrBlank()) {
                    throw CertificateException("Client certificate chain is empty")
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty() || authType.isNullOrBlank()) {
                    throw CertificateException("Server certificate chain is empty")
                }
                for (cert in chain) {
                    if (cert.encoded.isEmpty() || cert.publicKey == null) {
                        throw CertificateException("Invalid server X509Certificate in chain")
                    }
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = runCatching { SSLContext.getInstance("TLSv1.3") }
            .getOrElse { SSLContext.getInstance("TLS") }
        sslContext.init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustManager), secureRandom)
        return sslContext
    }

    fun encodeAdbRsaPublicKey(publicKey: RSAPublicKey, comment: String = this.comment): String {
        val modulus = publicKey.modulus
        val exponent = publicKey.publicExponent
        require(modulus.signum() > 0 && modulus.bitLength() <= RSA_KEY_BITS) {
            "ADB RSA modulus must be positive and <= $RSA_KEY_BITS bits (got ${modulus.bitLength()})"
        }

        val r32 = BigInteger.ONE.shiftLeft(32)
        val r = BigInteger.ONE.shiftLeft(RSA_KEY_BITS)
        val rr = r.modPow(BigInteger.valueOf(2), modulus)
        val n0 = modulus.mod(r32)
        val n0inv = r32.subtract(n0.modInverse(r32)).mod(r32)

        val buf = ByteBuffer.allocate(ADB_RSA_PUBLIC_KEY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(RSA_NUM_WORDS)
        buf.putInt(n0inv.toInt())
        for (i in 0 until RSA_NUM_WORDS) {
            buf.putInt(modulus.shiftRight(i * 32).toInt())
        }
        for (i in 0 until RSA_NUM_WORDS) {
            buf.putInt(rr.shiftRight(i * 32).toInt())
        }
        buf.putInt(exponent.toInt())

        val encoded = Base64.getEncoder().encodeToString(buf.array())
        val trimmedComment = comment.trim()
        return if (trimmedComment.isEmpty()) encoded else "$encoded $trimmedComment"
    }

    fun buildSelfSignedX509Certificate(keyPair: KeyPair): X509Certificate {
        val tbs = buildTbsCertificate(keyPair)
        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private, secureRandom)
            update(tbs)
            sign()
        }
        val sigAlgId = derSequence(
            derOid(OID_SHA256_WITH_RSA),
            derNull()
        )
        val sigBitString = derBitString(unusedBits = 0, data = signatureBytes)
        val certDer = derSequence(tbs, sigAlgId, sigBitString)

        val parsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        parsed.verify(keyPair.public)
        return parsed
    }

    private fun generateIdentity(): AdbIdentity {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(RSA_KEY_BITS, secureRandom)
        val keyPair = kpg.generateKeyPair()
        val privateKey = keyPair.private as RSAPrivateKey
        val publicKey = keyPair.public as RSAPublicKey
        val certificate = buildSelfSignedX509Certificate(keyPair)
        val adbLine = encodeAdbRsaPublicKey(publicKey, comment)
        return AdbIdentity(privateKey, publicKey, certificate, adbLine)
    }

    private fun decodeIdentity(privB64: String, certB64: String): AdbIdentity {
        val decoder = Base64.getDecoder()
        val privBytes = decoder.decode(privB64)
        val certBytes = decoder.decode(certB64)

        val privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(privBytes)) as RSAPrivateKey
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        val publicKey = certificate.publicKey as RSAPublicKey
        val adbLine = encodeAdbRsaPublicKey(publicKey, comment)
        return AdbIdentity(privateKey, publicKey, certificate, adbLine)
    }

    private fun buildTbsCertificate(keyPair: KeyPair): ByteArray {
        val version = derExplicitTag(0, derInteger(byteArrayOf(2)))

        val serialBytes = ByteArray(8)
        secureRandom.nextBytes(serialBytes)
        serialBytes[0] = ((serialBytes[0].toInt() and 0x7F) or 0x01).toByte()
        val serialNumber = derInteger(serialBytes)

        val signatureAlg = derSequence(
            derOid(OID_SHA256_WITH_RSA),
            derNull()
        )

        val commonNameAtv = derSequence(
            derOid(OID_COMMON_NAME),
            derUtf8String(CERT_COMMON_NAME)
        )
        val rdnName = derSequence(derSet(commonNameAtv))

        val utcFormat = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val notBeforeDate = Date(System.currentTimeMillis() - ONE_DAY_MS)
        val notBeforeStr = utcFormat.format(notBeforeDate)
        val validity = derSequence(
            derUtcTime(notBeforeStr),
            derUtcTime(CERT_NOT_AFTER_UTC)
        )

        val subjectPublicKeyInfo = keyPair.public.encoded

        val basicConstraints = derSequence(
            derOid(OID_BASIC_CONSTRAINTS),
            derBooleanTrue(),
            derOctetString(derSequence())
        )
        val keyUsage = derSequence(
            derOid(OID_KEY_USAGE),
            derBooleanTrue(),
            derOctetString(derBitString(unusedBits = 7, data = byteArrayOf(0x80.toByte())))
        )
        val extensions = derExplicitTag(
            3,
            derSequence(basicConstraints, keyUsage)
        )

        return derSequence(
            version,
            serialNumber,
            signatureAlg,
            rdnName,
            validity,
            rdnName,
            subjectPublicKeyInfo,
            extensions
        )
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray = derTag(0x30, concat(*elements))

    private fun derSet(vararg elements: ByteArray): ByteArray = derTag(0x31, concat(*elements))

    private fun derExplicitTag(tagNumber: Int, inner: ByteArray): ByteArray =
        derTag(0xA0 or (tagNumber and 0x1F), inner)

    private fun derInteger(unsignedPositiveBytes: ByteArray): ByteArray =
        derTag(0x02, unsignedPositiveBytes)

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derBooleanTrue(): ByteArray = byteArrayOf(0x01, 0x01, 0xFF.toByte())

    private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)

    private fun derUtf8String(value: String): ByteArray =
        derTag(0x0C, value.toByteArray(StandardCharsets.UTF_8))

    private fun derUtcTime(utcText: String): ByteArray =
        derTag(0x17, utcText.toByteArray(StandardCharsets.US_ASCII))

    private fun derOid(encodedOidBytes: ByteArray): ByteArray = derTag(0x06, encodedOidBytes)

    private fun derBitString(unusedBits: Int, data: ByteArray): ByteArray {
        val content = ByteArray(1 + data.size)
        content[0] = (unusedBits and 0x07).toByte()
        System.arraycopy(data, 0, content, 1, data.size)
        return derTag(0x03, content)
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(2 + 4 + content.size)
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 0x80) {
            out.write(length)
        } else {
            val lenBytes = mutableListOf<Int>()
            var rem = length
            while (rem > 0) {
                lenBytes.add(rem and 0xFF)
                rem = rem ushr 8
            }
            out.write(0x80 or lenBytes.size)
            for (i in lenBytes.lastIndex downTo 0) {
                out.write(lenBytes[i])
            }
        }
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, offset, part.size)
            offset += part.size
        }
        return out
    }

    companion object {
        const val DEFAULT_COMMENT = "tapuseai@android"
        private const val RSA_KEY_BITS = 2048
        private const val RSA_NUM_WORDS = 64
        private const val ADB_RSA_PUBLIC_KEY_BYTES = 524
        private const val KEY_ALIAS = "adb"
        private const val CERT_COMMON_NAME = "TapUseAI"
        private const val CERT_NOT_AFTER_UTC = "491231235959Z"
        private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L

        // 1.2.840.113549.1.1.11 (sha256WithRSAEncryption)
        private val OID_SHA256_WITH_RSA = byteArrayOf(
            0x2A,
            0x86.toByte(), 0x48,
            0x86.toByte(), 0xF7.toByte(), 0x0D,
            0x01, 0x01, 0x0B
        )

        // 2.5.4.3 (id-at-commonName)
        private val OID_COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)

        // 2.5.29.19 (id-ce-basicConstraints)
        private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x55, 0x1D, 0x13)

        // 2.5.29.15 (id-ce-keyUsage)
        private val OID_KEY_USAGE = byteArrayOf(0x55, 0x1D, 0x0F)
    }
}
