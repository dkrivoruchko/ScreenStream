package io.screenstream.verifier

import io.screenstream.verifier.internal.ClientPublicKey
import io.screenstream.verifier.internal.IssuanceRequest
import io.screenstream.verifier.internal.UnsignedProof
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class VerifierProtocolTest {
    @Test
    fun issueAndProveBindTheSameKeyToTheIntendedAction() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val post = fixture.posts.single()
        val request = post.request
        assertEquals("POST", request.method)
        assertEquals("$ISSUER/v1/verifier", request.url.toString())
        assertEquals("application/json", request.body?.contentType().toString())
        assertEquals(null, request.header("Content-Encoding"))
        val key = fixture.key.public as ECPublicKey
        val keyJson = post.verifyIssuance(key, fixture.requestHashes.single(), EVIDENCE)

        val fields = serviceFields()
        val signed = assertIs<ProofResult.Signed>(token.prove(fields))
        assertTrue(signed.jwt == JWT)
        assertTrue(signed.publicKeyJson == keyJson)
        val payload = decodeCanonical(signed.proof.split('.')[1]).decodeToString()
        val body = fields.toString().removeSurrounding("{", "}")
        assertEquals("""{"v":1,"aud":"$ISSUER",$body,"ath":"${digest("SHA-256", JWT)}"}""", payload)
        verify(key, signed.proof.substringBeforeLast('.'), signed.proof.substringAfterLast('.'))
    }

    @Test
    fun proofUsesTheCheckedSnapshotEvenIfNestedDataChangesWhileSuspended() = runTest {
        val token = VerifierFixture(this).acquire()
        val values = mutableListOf<JsonElement>(JsonPrimitive("9007199254740993"))
        val resource = mutableMapOf<String, JsonElement>("ids" to JsonArray(values))
        val fields = buildJsonObject {
            put("challenge", "example")
            put("resource", JsonObject(resource))
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { token.prove(fields) }
        values.clear()
        resource.clear()
        val signed = assertIs<ProofResult.Signed>(pending.await())
        val payload = decodeCanonical(signed.proof.split('.')[1]).decodeToString()
        assertTrue(payload.contains(""""resource":{"ids":["9007199254740993"]}"""))
    }

    @Test
    fun sharedVectorsMatchIssuanceAndBothProofInputs() {
        for (algorithm in listOf("ES256", "ML-DSA-65")) {
            val text = checkNotNull(javaClass.getResourceAsStream("/v1/$algorithm.json")).bufferedReader().use { it.readText() }
            val vector = Json.parseToJsonElement(text).jsonObject
            fun field(name: String) = vector.getValue(name).jsonPrimitive.content
            val spki = decodeCanonical(field("clientSpki"))
            val publicKey = if (algorithm == "ES256") {
                KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
            } else {
                // The JDK 21 test worker can exercise the wire encoding without an ML-DSA provider.
                object : PublicKey {
                    override fun getAlgorithm() = algorithm
                    override fun getFormat() = "X.509"
                    override fun getEncoded() = spki
                }
            }
            val key = ClientPublicKey.from(publicKey)
            assertEquals(field("key"), key.json)
            assertEquals(field("jkt"), key.thumbprint)
            val request = IssuanceRequest(field("iss"), key, field("requestId"))
            assertEquals(field("requestHash"), request.requestHash)
            assertEquals(field("P"), request.signingInput(field("playToken")))
            fun signature(name: String): String {
                val bytes = if (algorithm == "ES256") {
                    decodeCanonical(vector.getValue("der").jsonObject.getValue(name).jsonPrimitive.content)
                } else {
                    decodeCanonical(field(name + "Signature"))
                }
                return key.encodeJoseSignature(bytes)
            }

            val post = request.encodeBody(field("playToken"), signature("issue"))
            assertEquals(field("post"), post.decodeToString())
            fun proof(fields: JsonObject) = UnsignedProof(field("iss"), key, field("credential"), fields)
            val flat = proof(vector.getValue("expected").jsonObject)
            assertEquals(field("proofInput"), flat.signingInput)
            assertEquals(field("proof"), flat.toCompactJws(signature("proof")))
            val nested = proof(vector.getValue("nestedFields").jsonObject)
            assertEquals(field("nestedProofInput"), nested.signingInput)

            // Account for both separators and the actual signature width before signing.
            fun padded(size: Int) = proof(buildJsonObject { put("pad", "x".repeat(size)) })
            val payloadBytes = decodeCanonical(padded(0).signingInput.substringAfter('.')).size
            val available = 8192 - flat.signingInput.substringBefore('.').length - 2 - field("proofSignature").length
            val limit = available * 3 / 4 - payloadBytes
            padded(limit)
            assertFailsWith<IllegalArgumentException> { padded(limit + 1) }
        }
    }
}

// Use the fixture's key and the evidence returned by Play, independent of the POST.
internal fun CapturedPost.verifyIssuance(key: ECPublicKey, playHash: String, evidence: String): String {
    val wire = body
    val post = JSONObject(wire)
    val id = post.getString("requestId")
    assertEquals(16, decodeCanonical(id).size)
    fun coordinate(value: BigInteger): String = encode(value.toString(16).padStart(64, '0').hexToByteArray())
    val keyJson = """{"crv":"P-256","kty":"EC","x":"${coordinate(key.w.affineX)}","y":"${coordinate(key.w.affineY)}"}"""
    val thumbprint = digest("SHA-256", keyJson)
    val requestHash = digest("SHA-384", "ssv1.issue\n$ISSUER\n$id\nES256\n$thumbprint")
    assertTrue(requestHash == playHash, "Play hash does not bind this request")
    val signature = post.getString("sig")
    val expected = """{"v":1,"requestId":"$id","key":$keyJson,"playToken":"$evidence","sig":"$signature"}"""
    assertTrue(expected == wire, "Unexpected issuance body")
    verify(key, "ssv1.issue-proof\n$requestHash\n${digest("SHA-384", evidence)}", signature)
    return keyJson
}

private fun decodeCanonical(value: String): ByteArray {
    val bytes = Base64.getUrlDecoder().decode(value)
    assertTrue(encode(bytes) == value, "Expected canonical unpadded base64url")
    return bytes
}

private fun verify(key: PublicKey, input: String, signature: String) {
    val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
    verifier.initVerify(key)
    verifier.update(input.encodeToByteArray())
    val bytes = decodeCanonical(signature)
    assertEquals(64, bytes.size)
    assertTrue(verifier.verify(bytes))
}
