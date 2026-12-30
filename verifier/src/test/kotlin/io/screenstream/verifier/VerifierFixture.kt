package io.screenstream.verifier

import android.app.Activity
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityDialogRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import io.screenstream.verifier.internal.ClientSigner
import io.screenstream.verifier.internal.VerifierPlatform
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

// Public v1 example values. Each issuance still creates a new request ID and real signatures.
internal const val ISSUER = "https://verifier.example.org"
internal const val EVIDENCE = "example.opaque-play-token_+/="
internal const val JWT = "aGVhZGVy.cGF5bG9hZA.c2lnbmF0dXJl"
internal const val DENIED = """{"v":1,"code":"denied"}"""

internal fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
internal fun digest(algorithm: String, value: String): String =
    encode(MessageDigest.getInstance(algorithm).digest(value.encodeToByteArray()))

private val random = SecureRandom()

internal fun serviceFields() = buildJsonObject {
    put("chal", encode(ByteArray(32).also(random::nextBytes)))
    put("svc", "service")
    put("op", "example")
    put("id", "9007199254740993")
}

internal fun generatedKey(): KeyPair = KeyPairGenerator.getInstance("EC").run {
    initialize(ECGenParameterSpec("secp256r1"))
    generateKeyPair()
}

internal fun evidence(value: String): StandardIntegrityToken = object : StandardIntegrityToken() {
    override fun token() = value

    @Deprecated("Unused Play dialog")
    override fun showDialog(activity: Activity, type: Int): Task<Int> = throw AssertionError("Unexpected dialog")
}

internal fun issued(jwt: String = JWT, seconds: Int = 300) =
    """{"v":1,"code":"issued","credential":"$jwt","expiresIn":$seconds}"""

internal fun Request.reply(code: Int = 200, json: String = issued()): Response = Response.Builder()
    .request(this)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message("Synthetic response")
    .body(json.toResponseBody())
    .build()

internal class CapturedPost(val request: Request) {
    val body = Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8()
}

internal fun TokenResult.assertUnavailable(hint: RecoveryHint = RecoveryHint.None, code: Int? = null) {
    val failure = assertIs<TokenResult.Unavailable>(this)
    assertEquals(hint, failure.recoveryHint)
    assertEquals(code, failure.playErrorCode)
}

// Advance to the next event only. A sleep advances elapsed time without running coroutine timers.
internal fun sleepDevice(millis: Long) = ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(millis))

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.advanceToEvent(millis: Long) {
    advanceTimeBy(millis.milliseconds)
    ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
    runCurrent()
}

internal class VerifierFixture(scope: TestScope, supportsMlDsa: Boolean = false) : StandardIntegrityManager {
    private var storedKey: KeyPair? = generatedKey()
    var key: KeyPair
        get() = checkNotNull(storedKey)
        set(value) {
            storedKey = value
        }
    var loadKey: () -> KeyPair? = { storedKey }
    var deleteKey: () -> Unit = { storedKey = null }
    var replaceKey: () -> KeyPair = { generatedKey().also { key = it } }
    var storeOpens = 0
        private set
    var prepare: (StandardIntegrityTokenProvider) -> Task<StandardIntegrityTokenProvider> = { Tasks.forResult(it) }
    var requestToken: () -> Task<StandardIntegrityToken> = { Tasks.forResult(evidence(EVIDENCE)) }
    var respond: Request.() -> Response = { reply() }

    val requestHashes = mutableListOf<String>()
    val generatedAlgorithms = mutableListOf<String>()
    val posts = mutableListOf<CapturedPost>()
    val failures = mutableListOf<VerifierFailure>()
    var onFailure: () -> Unit = {}

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        posts.add(CapturedPost(request))
        request.respond()
    }.build()

    val keySlot = ClientSigner.KeySlot(
        openStore = {
            storeOpens++
            object : ClientSigner.Store {
                override fun read() = loadKey()
                override fun delete() = deleteKey()
            }
        },
        generate = { algorithm ->
            generatedAlgorithms.add(algorithm)
            replaceKey()
        },
        mlDsaAlgorithm = { if (supportsMlDsa) "ML-DSA-65" else null },
    )
    private val dispatcher = StandardTestDispatcher(scope.testScheduler)
    val verifier = newClient()

    fun newClient(io: CoroutineDispatcher = dispatcher) = Verifier(
        RuntimeEnvironment.getApplication(), ISSUER, 123, VerifierPlatform(io, this, http, keySlot),
    ) {
        failures.add(it)
        onFailure()
    }

    override fun prepareIntegrityToken(request: PrepareIntegrityTokenRequest): Task<StandardIntegrityTokenProvider> =
        prepare(StandardIntegrityTokenProvider {
            requestHashes.add(checkNotNull(it.requestHash()))
            requestToken()
        })

    override fun showDialog(request: StandardIntegrityDialogRequest): Task<Int> = throw AssertionError("Unexpected dialog")

    suspend fun acquire() = assertIs<TokenResult.VerificationToken>(verifier.acquireToken())
    suspend fun prefetch() = assertIs<TokenResult.VerificationToken>(verifier.prefetchToken())
}
