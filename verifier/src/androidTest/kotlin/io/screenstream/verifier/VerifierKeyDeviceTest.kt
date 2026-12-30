package io.screenstream.verifier

import android.app.Activity
import android.os.Bundle
import android.os.Process
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityDialogRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import io.screenstream.verifier.internal.VerifierPlatform
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.runner.RunWith
import java.io.Closeable
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class VerifierKeyDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun clientsShareTheKeyPairAndRecoverFromReplacementAndLoss() {
        // Never touch an installed app's alias or an entry left by another test.
        val context = instrumentation.targetContext
        val uid = Process.myUid()
        assertEquals(TEST_PACKAGE, instrumentation.context.packageName)
        assertEquals(TEST_PACKAGE, context.packageName)
        assertEquals(uid, instrumentation.context.applicationInfo.uid)
        assertEquals(uid, context.applicationInfo.uid)
        assertEquals(listOf(TEST_PACKAGE), context.packageManager.getPackagesForUid(uid)?.toList())
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(store.containsAlias(ALIAS))
        // Preserve the original failure if cleanup also fails.
        Closeable {
            store.deleteEntry(ALIAS)
            assertFalse(store.containsAlias(ALIAS))
        }.use {
            runBlocking {
                val first = Peer(store)
                val firstKey = first.issueAndVerify().publicKeyJson
                val recreated = Peer(store)
                val current = recreated.issueAndVerify()
                assertTrue(firstKey == current.publicKeyJson, "Recreation changed the client key pair")
                assertTrue(recreated.verifier.replaceClientKeyPair())
                assertIs<ProofResult.StaleToken>(first.prove())
                assertIs<ProofResult.StaleToken>(recreated.prove())
                val replacement = recreated.issueAndVerify()
                assertTrue(firstKey != replacement.publicKeyJson, "Replacement reused the old client key pair")
                assertTrue(first.issueAndVerify().publicKeyJson == replacement.publicKeyJson)
                store.deleteEntry(ALIAS)
                assertIs<ProofResult.StaleToken>(recreated.prove())
                val recovered = recreated.issueAndVerify()
                assertTrue(recovered.publicKeyJson != replacement.publicKeyJson, "Recovery reused the lost key")
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("initialAlgorithm", JSONObject(firstKey).optString("alg", "ES256"))
                    putString("replacementAlgorithm", JSONObject(replacement.publicKeyJson).optString("alg", "ES256"))
                })
            }
        }
    }

    private inner class Peer(private val store: KeyStore) : StandardIntegrityManager {
        private val requestHashes = mutableListOf<String>()
        private val posts = mutableListOf<String>()
        private lateinit var token: TokenResult.VerificationToken
        private val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            posts.add(Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8())
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"v":1,"code":"issued","credential":"$CREDENTIAL","expiresIn":300}""".toResponseBody())
                .build()
        }.build()
        val verifier = Verifier(instrumentation.targetContext, ISSUER, 1, VerifierPlatform(play = this, http = http))

        override fun prepareIntegrityToken(request: PrepareIntegrityTokenRequest): Task<StandardIntegrityTokenProvider> =
            Tasks.forResult(StandardIntegrityTokenProvider {
                requestHashes.add(checkNotNull(it.requestHash()))
                Tasks.forResult(object : StandardIntegrityToken() {
                    override fun token() = EVIDENCE

                    @Deprecated("Unused Play dialog")
                    override fun showDialog(activity: Activity, type: Int): Task<Int> = throw AssertionError("Unexpected dialog")
                })
            })

        override fun showDialog(request: StandardIntegrityDialogRequest): Task<Int> = throw AssertionError("Unexpected dialog")

        private fun freshNonce() = Base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes), FLAGS)

        suspend fun prove(nonce: String = freshNonce()): ProofResult = token.prove(buildJsonObject {
            put("chal", nonce)
            put("svc", "service")
            put("op", "example")
            putJsonObject("resource") {
                put("id", "9007199254740993")
                put("path", "a/b")
                putJsonArray("tags") {
                    add("雪\"")
                    add(JsonNull)
                    add("\b\u000C\u0001\u2028")
                    add(-9_007_199_254_740_991L)
                    add(true)
                }
            }
        })

        suspend fun issueAndVerify(): ProofResult.Signed {
            token = assertIs<TokenResult.VerificationToken>(verifier.acquireToken())
            // Consume each exchange once so a previous POST cannot satisfy a new issuance.
            val requestHash = requestHashes.single()
            val wire = posts.single()
            requestHashes.clear()
            posts.clear()

            val nonce = freshNonce()
            val signed = assertIs<ProofResult.Signed>(prove(nonce))
            assertTrue(signed.jwt == CREDENTIAL)
            val post = JSONObject(wire)
            val key = post.getJSONObject("key")
            // Derive the expected v1 key independently from the certificate, including JWK field order.
            val publicKey = store.getCertificate(ALIAS).publicKey
            val alg: String
            val keyJson: String
            if (publicKey is ECPublicKey) {
                alg = "ES256"
                fun coordinate(value: BigInteger) = Base64.encodeToString(value.toString(16).padStart(64, '0').hexToByteArray(), FLAGS)
                val x = coordinate(publicKey.w.affineX)
                val y = coordinate(publicKey.w.affineY)
                keyJson = """{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}"""
            } else {
                alg = "ML-DSA-65"
                val spki = publicKey.encoded
                val pub = Base64.encodeToString(spki, spki.size - 1952, 1952, FLAGS)
                keyJson = """{"alg":"ML-DSA-65","kty":"AKP","pub":"$pub"}"""
            }
            assertTrue(signed.publicKeyJson == keyJson, "Unexpected proof key")
            val id = post.getString("requestId")
            val sig = post.getString("sig")
            val jkt = digest("SHA-256", keyJson)
            val expected = """{"v":1,"requestId":"$id","key":$keyJson,"playToken":"$EVIDENCE","sig":"$sig"}"""
            assertTrue(wire == expected, "POST must carry the proof key and original evidence")
            assertTrue(requestHash == digest("SHA-384", "ssv1.issue\n$ISSUER\n$id\n$alg\n$jkt"))
            verify(key, alg, "ssv1.issue-proof\n$requestHash\n${digest("SHA-384", EVIDENCE)}", sig)

            val header = """{"alg":"$alg","typ":"ssv-proof+jws"}"""
            val ath = digest("SHA-256", CREDENTIAL)
            // The control characters use JSON escapes. U+2028 stays literal in the signed UTF-8 bytes.
            val tags = """["雪\"",null,"\b\f\u0001${'\u2028'}",-9007199254740991,true]"""
            val resource = """{"id":"9007199254740993","path":"a/b","tags":$tags}"""
            val payload = """{"v":1,"aud":"$ISSUER","chal":"$nonce","svc":"service","op":"example","resource":$resource,"ath":"$ath"}"""
            val input = Base64.encodeToString(header.encodeToByteArray(), FLAGS) + "." +
                    Base64.encodeToString(payload.encodeToByteArray(), FLAGS)
            assertTrue(input == signed.proof.substringBeforeLast('.'), "Unexpected proof input")
            verify(key, alg, input, signed.proof.substringAfterLast('.'))
            // Only the standalone test's synthetic exchange can be exported to the offline verifier.
            if (InstrumentationRegistry.getArguments().getString("verifierSample") == "true") {
                val sample = Base64.encodeToString(wire.encodeToByteArray(), FLAGS) + "." + signed.proof
                instrumentation.sendStatus(2, Bundle().apply { putString("verifierSample", sample) })
            }
            return signed
        }
    }

    // Rebuild the verifier's public input from the transmitted JWK, independently of the stored certificate.
    private fun verify(key: JSONObject, alg: String, input: String, signature: String) {
        val raw = decode(signature)
        val verifier: Signature
        val bytes: ByteArray
        when (alg) {
            "ES256" -> {
                val spki = "3059301306072a8648ce3d020106082a8648ce3d03010703420004".hexToByteArray() +
                        decode(key.getString("x")) + decode(key.getString("y"))
                verifier = Signature.getInstance("SHA256withECDSA")
                verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)))
                assertEquals(64, raw.size)
                fun integer(start: Int): ByteArray {
                    val positive = BigInteger(1, raw.copyOfRange(start, start + 32)).toByteArray()
                    return byteArrayOf(2, positive.size.toByte()) + positive
                }

                val pair = integer(0) + integer(32)
                bytes = byteArrayOf(0x30, pair.size.toByte()) + pair
            }

            "ML-DSA-65" -> {
                val spki = "308207b2300b0609608648016503040312038207a100".hexToByteArray() + decode(key.getString("pub"))
                verifier = Signature.getInstance(alg)
                verifier.initVerify(KeyFactory.getInstance(alg).generatePublic(X509EncodedKeySpec(spki)))
                bytes = raw
            }

            else -> error("Unknown client algorithm")
        }
        verifier.update(input.encodeToByteArray())
        assertTrue(verifier.verify(bytes))
    }

    private fun decode(value: String): ByteArray {
        val bytes = Base64.decode(value, FLAGS)
        assertTrue(Base64.encodeToString(bytes, FLAGS) == value, "Expected canonical unpadded base64url")
        return bytes
    }

    private fun digest(algorithm: String, value: String): String =
        Base64.encodeToString(MessageDigest.getInstance(algorithm).digest(value.encodeToByteArray()), FLAGS)

    private companion object {
        const val TEST_PACKAGE = "io.screenstream.verifier.test"
        const val ALIAS = "io.screenstream.verifier.client"
        const val ISSUER = "https://verifier.example.org"
        const val EVIDENCE = "synthetic"
        const val CREDENTIAL = "YQ.Yg.Yw"
        const val FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    }
}
