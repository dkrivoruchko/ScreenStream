package io.screenstream.verifier

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class VerifierInputTest {
    @Test
    fun issuerMustBeAnExactHttpsOrigin() {
        val context = RuntimeEnvironment.getApplication()
        val label = "a".repeat(63)
        val longest = "$label.$label.$label.${"a".repeat(61)}"
        for (host in listOf("example.org", "auth.dev.example.org", "xn--bcher-kva.example", longest)) {
            Verifier(context, "https://$host", 1)
        }
        for (issuer in listOf(
            "https://${longest}a", "https://${label}a.org", "http://example.org", "HTTPS://example.org",
            "https://localhost", "https://example.org.", "https://example..org", "https://-a.org", "https://a-.org",
            "https://example.123", "https://example.0x", "https://example.0xff", "https://127.0.0.1", "https://[::1]",
            "https://Example.org", "https://bücher.example", "https://*.example", "https://%61.example", " $ISSUER",
            "https://user@example.org", "$ISSUER:443", "$ISSUER/", "$ISSUER/path", "$ISSUER?", "$ISSUER#x",
        )) {
            assertFailsWith<IllegalArgumentException>(issuer) { Verifier(context, issuer, 1) }
        }
    }

    @Test
    fun playProjectNumberMustBePositive() {
        val context = RuntimeEnvironment.getApplication()
        for (project in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException> { Verifier(context, ISSUER, project) }
        }
    }

    @Test
    fun invalidServiceFieldsNeverReachKeystore() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val opens = fixture.storeOpens
        suspend fun reject(fields: JsonObject) {
            assertFailsWith<IllegalArgumentException> { token.prove(fields) }
        }
        reject(buildJsonObject {})
        for (name in listOf("v", "aud", "ath", "0", "123", "\uD800")) {
            reject(buildJsonObject { put(name, "value") })
        }
        // JsonObject delegates to the supplied map, whose keys can use identity equality.
        val duplicates = IdentityHashMap<String, JsonElement>()
        repeat(2) { duplicates[String(charArrayOf('k'))] = JsonPrimitive(it) }
        val cycle = mutableListOf<JsonElement>()
        cycle.add(JsonArray(cycle))
        val invalid = listOf(
            JsonObject(duplicates), JsonArray(cycle), JsonPrimitive("\uDC00"), JsonPrimitive("雪".repeat(3000)),
            JsonPrimitive(9007199254740992L), JsonPrimitive(-9007199254740992L),
            JsonPrimitive(0.5), JsonPrimitive(Double.NaN), buildJsonObject { put("01", 1) },
            JsonUnquotedLiteral("-0"), JsonUnquotedLiteral("1e2"), JsonUnquotedLiteral("01"),
            JsonUnquotedLiteral("""1,"aud":"injected""""), JsonUnquotedLiteral("TRUE"),
        )
        for (value in invalid) {
            reject(buildJsonObject { put("data", JsonArray(listOf(value))) })
        }
        assertEquals(opens, fixture.storeOpens)
        val valid = buildJsonObject {
            put("data", buildJsonObject {
                put("v", 9007199254740991L)
                put("aud", -9007199254740991L)
                put("ath", true)
                put("empty", buildJsonObject {})
                put("emoji", "🔬")
            })
        }
        assertIs<ProofResult.Signed>(token.prove(valid))
    }
}
