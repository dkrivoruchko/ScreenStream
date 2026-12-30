package io.screenstream.verifier.internal

import android.util.JsonReader
import android.util.JsonToken
import io.screenstream.verifier.VerifierFailure.Reason
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.StringReader
import java.security.SecureRandom

internal class IssuanceRequest(
    issuer: String,
    val publicKey: ClientPublicKey,
    private val requestId: String = base64Url.encode(ByteArray(16).also(random::nextBytes)),
) {
    private companion object {
        val random = SecureRandom()
    }

    val requestHash = "ssv1.issue\n$issuer\n$requestId\n${publicKey.joseAlgorithm}\n${publicKey.thumbprint}"
        .encodeToByteArray()
        .base64UrlDigest("SHA-384")

    fun signingInput(playToken: String): String {
        require(playToken.length in 1..(24 * 1024))
        require(playToken.all { (it in '!'..'~') && (it != '"') && (it != '\\') })
        val playTokenHash = playToken.encodeToByteArray().base64UrlDigest("SHA-384")
        return "ssv1.issue-proof\n$requestHash\n$playTokenHash"
    }

    // Preserve v1 member order and literal slashes. After signingInput validates playToken,
    // the restricted alphabets allow direct interpolation without JSON escaping.
    fun encodeBody(playToken: String, signature: String): ByteArray {
        val json = """{"v":1,"requestId":"$requestId","key":${publicKey.json},"playToken":"$playToken","sig":"$signature"}"""
        return json.encodeToByteArray().also { check(it.size <= (32 * 1024)) }
    }
}

private const val MAX_PROOF_BYTES = 8192
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

internal class UnsignedProof(
    issuer: String,
    val publicKey: ClientPublicKey,
    credential: String,
    serviceFields: JsonObject,
) {
    val signingInput: String

    init {
        val header = """{"alg":"${publicKey.joseAlgorithm}","typ":"ssv-proof+jws"}"""
        val tokenHash = credential.encodeToByteArray().base64UrlDigest("SHA-256")
        val payload = encodeProofPayload(issuer, serviceFields, tokenHash)
        signingInput = base64Url.encode(header.encodeToByteArray()) + "." + base64Url.encode(payload)
        // Reserve the separator and unpadded JOSE signature before asking Keystore to sign.
        require(signingInput.length + 1 + publicKey.encodedSignatureLength <= MAX_PROOF_BYTES)
    }

    fun toCompactJws(signature: String): String = "$signingInput.$signature"
}

private fun encodeProofPayload(issuer: String, fields: JsonObject, tokenHash: String): ByteArray {
    require(fields.isNotEmpty())
    val output = StringBuilder()
    // Check and copy each value in one pass. Bound growth even for cyclic collections
    // and keep deeply nested inputs off the call stack.
    val write = DeepRecursiveFunction<JsonElement, Unit> { element ->
        require(output.length <= MAX_PROOF_BYTES)
        when (element) {
            is JsonObject -> {
                val root = element === fields
                val names = HashSet<String>()
                if (root) output.append("""{"v":1,"aud":"$issuer"""") else output.append('{')
                for ((name, value) in element) {
                    if (root) require(name != "v" && name != "aud" && name != "ath")
                    // JSON.stringify reorders integer index names.
                    require(name.length <= MAX_PROOF_BYTES && (name.isEmpty() || !name.all { it in '0'..'9' }))
                    if (root || names.isNotEmpty()) output.append(',')
                    require(names.add(name))
                    output.append(JsonPrimitive(name)).append(':')
                    callRecursive(value)
                }
                if (root) output.append(""","ath":"$tokenHash"""")
                output.append('}')
            }

            is JsonArray -> {
                output.append('[')
                for ((index, value) in element.withIndex()) {
                    if (index != 0) output.append(',')
                    callRecursive(value)
                }
                output.append(']')
            }

            is JsonPrimitive -> {
                val text = element.content
                require(text.length <= MAX_PROOF_BYTES)
                // JsonUnquotedLiteral can contain arbitrary text, including JSON delimiters.
                if (!element.isString && text != "true" && text != "false" && text != "null") {
                    val number = requireNotNull(text.toLongOrNull())
                    require(number in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER && number.toString() == text)
                }
                output.append(element)
            }
        }
    }
    write(fields)
    return try {
        output.toString().encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Unpaired surrogate in service fields")
    }
}

internal sealed interface IssuancePostResult {
    class Issued(val jwt: String, val expiresInSeconds: Int) : IssuancePostResult
    data object Denied : IssuancePostResult
    class Failed(val reason: Reason, val status: Int?, val retryable: Boolean = false) : IssuancePostResult

    companion object {
        private val disallowedEscapePattern = Regex("""\\(?!u[0-9A-Fa-f]{4})""")

        fun failureForStatus(status: Int): IssuancePostResult = when (status) {
            200, 403 -> Failed(Reason.MalformedReply, status)
            429, in 500..599 -> Failed(Reason.Http, status, retryable = true)
            else -> Failed(Reason.Http, status)
        }

        /** Validates the response envelope and treats credential claims as opaque. */
        fun parse(status: Int, bytes: ByteArray): IssuancePostResult = when (status) {
            200 -> readEnvelope(bytes)?.let(::parseIssued)
            403 -> readEnvelope(bytes)?.let { fields ->
                if ((fields["code"] == "denied") && (fields.size == 2)) Denied else null
            }

            else -> null
        } ?: failureForStatus(status)

        private fun parseIssued(fields: Map<String, String>): Issued? {
            if (fields["code"] != "issued") return null
            val credential = fields["credential"] ?: return null
            if ((credential.length > 8192) || !hasValidSegments(credential)) return null
            val expiresInText = fields["expiresIn"] ?: return null
            val expiresInSeconds = expiresInText.toIntOrNull() ?: return null
            if (expiresInSeconds !in 1..3600) return null
            if (expiresInSeconds.toString() != expiresInText) return null
            return Issued(credential, expiresInSeconds)
        }

        private fun hasValidSegments(credential: String): Boolean {
            val segments = credential.split('.', limit = 4)
            return segments.size == 3 && try {
                // The unpadded decoder also rejects nonzero trailing bits.
                segments.all { base64Url.decode(it).isNotEmpty() }
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        private fun readEnvelope(bytes: ByteArray): Map<String, String>? = try {
            readFields(bytes)?.takeIf { it["v"] == "1" }
        } catch (_: Exception) {
            null
        }

        private fun readFields(bytes: ByteArray): Map<String, String>? {
            val json = bytes.decodeToString(throwOnInvalidSequence = true)
            // JsonReader can accept semicolon separators and nonstandard escapes even in strict mode.
            // Valid fields contain no semicolons and need at most Unicode escapes.
            if (json.startsWith('\uFEFF') || (';' in json) || disallowedEscapePattern.containsMatchIn(json)) return null
            val fields = mutableMapOf<String, String>()
            JsonReader(StringReader(json)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    val expectedTokenType = when (name) {
                        "code", "credential" -> JsonToken.STRING
                        "v", "expiresIn" -> JsonToken.NUMBER
                        else -> return null
                    }
                    if ((name in fields) || (reader.peek() != expectedTokenType)) return null
                    fields[name] = reader.nextString()
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null
            }
            return fields
        }
    }
}
