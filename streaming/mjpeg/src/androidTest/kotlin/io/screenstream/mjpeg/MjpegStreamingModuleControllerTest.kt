package io.screenstream.mjpeg

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.mjpeg.DeviceCaptureDriver.Companion.matchesTarget
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.media.MjpegMultipartConnection
import io.screenstream.mjpeg.ui.main.MjpegStatisticsUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Real consent, production Service/Engine and CIO in the library's own test APK. */
@RunWith(AndroidJUnit4::class)
internal class MjpegStreamingModuleControllerDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun stopKeepsViewerAndStatisticsForRestartAndExitReleasesThePort() = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val host = fixture.host
            val port = host.port
            val logo = placeholder
            assertContentEquals(logo, requestJpeg(port), "Inactive /jpeg must contain the production placeholder")
            MjpegMultipartConnection(port).use { stream ->
                assertContentEquals(logo, stream.nextFrame(), "Inactive multipart must contain the production placeholder")

                val firstAttempt = startCapture(host)
                val redJpeg = awaitJpegTarget(port, green = false)
                stream.awaitTarget(green = false)

                compose.runOnUiThread { host.showGreenTarget.value = true }
                val greenJpeg = awaitJpegTarget(port, green = true)
                saveJpegEvidence("red-target", redJpeg)
                saveJpegEvidence("green-target", greenJpeg)
                stream.awaitTarget(green = true)

                val statistics = MjpegStatisticsUi(compose, context)
                statistics.expand()
                val firstTotals = awaitLiveStatistics(host, firstAttempt, statistics)
                val laterTotals = awaitLiveStatistics(host, firstAttempt, statistics, previous = firstTotals)
                saveTextEvidence("live-statistics", "first=$firstTotals; later=$laterTotals\n")

                compose.onNodeWithContentDescription(context.getString(R.string.mjpeg_stream_stop_capture)).assertIsEnabled().performClick()
                awaitHostCondition(host, "capture stop") { runningModule(host)?.status?.let { !it.isStreaming && it.captureAttempt == null } == true }
                awaitHostCondition(host, "post-stop placeholder") { requestJpeg(port).contentEquals(logo) }
                stream.awaitFrame("post-stop placeholder") { it.contentEquals(logo) }
                assertTrue(serviceIsRunning(), "Stop must preserve the production Service")

                awaitHostCondition(host, "stopped frame-rate chart is unavailable") { statistics.readCurrentFps() == null }
                val stoppedTotals = statistics.readFrameTotals()
                assertTrue(stoppedTotals.produced >= laterTotals.produced, "Stop must retain the last live Produced lower bound")
                assertTrue(stoppedTotals.encoded >= laterTotals.encoded, "Stop must retain the last live Encoded lower bound")
                saveTextEvidence("stopped-statistics", "$stoppedTotals; currentFps=unavailable\n")

                compose.runOnUiThread { host.showGreenTarget.value = false }
                awaitStartButton(host)
                val secondAttempt = startCapture(host)
                assertNotEquals(firstAttempt, secondAttempt, "Restart must own a new attempt")
                awaitJpegTarget(port, green = false)
                stream.awaitTarget(green = false)
                // The first attempt may have ended on red. Require fresh progress on both responses.
                compose.runOnUiThread { host.showGreenTarget.value = true }
                awaitJpegTarget(port, green = true)
                stream.awaitTarget(green = true)
                // Counts can reset on restart. Require progress relative to the new attempt's own sample.
                val restartTotals = awaitLiveStatistics(host, secondAttempt, statistics)
                val laterRestartTotals = awaitLiveStatistics(host, secondAttempt, statistics, previous = restartTotals)
                saveTextEvidence("restarted-statistics", "first=$restartTotals; later=$laterRestartTotals\n")
                val restarted = assertNotNull(runningModule(host)?.status)
                assertEquals(secondAttempt, restarted.captureAttempt)
                assertTrue(restarted.isStreaming)
                assertEquals(firstAttempt, host.systemConsentAttempts.first())
                val consentAttempts = host.systemConsentAttempts + host.reusedConsentAttempts
                assertEquals(listOf(firstAttempt, secondAttempt), consentAttempts)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    assertTrue(host.reusedConsentAttempts.isEmpty(), "Each capture needs fresh system consent")
                }

                exitAndAssertResourcesReleased(host, stream, expectedInstanceId = secondAttempt.instanceId)
            }
        }
    }

    @Test
    fun approvalAfterExitLeavesTheOldInstanceClosedAndTheNextCaptureNeedsConsent() = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val host = fixture.host
            MjpegMultipartConnection(host.port).use { stream ->
                stream.nextFrame()
                val pending = submitCapture(host)
                assertTrue(pending.usesSystemConsent, "First attempt must submit real Android consent")
                awaitConsentDialog()
                awaitHostCondition(host, "Android consent launch request code") { host.consentLaunchReceipts.any { it.attempt == pending.attempt } }
                assertTrue(host.consentResultReceipts.none { it.attempt == pending.attempt })
                exitAndAssertResourcesReleased(host, stream, pending.attempt.instanceId)
                val exitedAt = SystemClock.elapsedRealtime()
                check(isConsentDialogVisible()) {
                    "Exit and resource shutdown were established, but Android dismissed the consent dialog. " +
                            "Late-approved-result coverage is UNQUALIFIED on this runtime; no old approval was delivered."
                }
                approveSystemConsent()
                awaitActivityResult(host, pending.attempt, Activity.RESULT_OK)
                val receipt = host.consentResultReceipts.single { it.attempt == pending.attempt }
                assertTrue(receipt.receivedAtElapsedMillis >= exitedAt)
                // The Activity received the old result. A retired Core launcher may already be detached.
                compose.waitForIdle()
                assertIs<StreamingModuleManager.State.Closed>(host.manager.state.value)
                assertFalse(serviceIsRunning(), "Late result restarted the Service")
                assertFalse(canConnect(host.port), "Late result reopened the listener")
                assertPortReusable(host.port)
                openModule(host, afterExit = true)
                val next = startCapture(host)
                assertNotEquals(pending.attempt.instanceId, next.instanceId)
                assertEquals(2, host.systemConsentAttempts.size)
                assertTrue(host.reusedConsentAttempts.isEmpty())
                awaitJpegTarget(host.port, green = false)
                MjpegMultipartConnection(host.port).use { reopened ->
                    reopened.awaitTarget(green = false)
                    exitAndAssertResourcesReleased(host, reopened, next.instanceId)
                }
            }
        }
    }

    private fun DeviceCaptureDriver.awaitLiveStatistics(
        host: MjpegCaptureTestHost,
        attempt: StreamingModule.CaptureAttemptId,
        statistics: MjpegStatisticsUi,
        previous: MjpegStatisticsUi.FrameTotals? = null,
    ): MjpegStatisticsUi.FrameTotals {
        val minimumProduced = previous?.produced?.plus(1) ?: 2L
        val minimumEncoded = previous?.encoded?.plus(1) ?: 2L
        var totals: MjpegStatisticsUi.FrameTotals? = null
        var green = !host.showGreenTarget.value
        compose.runOnUiThread { host.showGreenTarget.value = green }
        // Keep the source changing across the session's periodic JPEG samples and independent capture updates.
        awaitHostCondition(host, "live Produced >= $minimumProduced, Encoded >= $minimumEncoded and positive FPS") {
            assertEquals(attempt, runningModule(host)?.status?.captureAttempt)
            assertEquals(true, runningModule(host)?.status?.isStreaming, "Statistics checkpoints require the same live capture")
            if (!matchesTarget(requestJpeg(host.port), green = green)) return@awaitHostCondition false
            val currentFps = statistics.readCurrentFps()
            val observed = statistics.readFrameTotals()
            if (observed.produced >= minimumProduced && observed.encoded >= minimumEncoded && currentFps != null && currentFps > 0.0) {
                totals = observed
                true
            } else {
                green = !green
                compose.runOnUiThread { host.showGreenTarget.value = green }
                false
            }
        }
        return assertNotNull(totals)
    }
}

/** Denied/granted UI and external reachability; no independent kernel-blocking or live-capture claim. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 37)
internal class MjpegStreamingModuleControllerLanPermissionTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun localNetworkGrantAddsTheExternalEndpointWhileLoopbackSurvives() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Requires tools/android-tests/lan_peer.py and a real external peer", arguments.containsKey("lanRunId"))
        val support = DeviceCaptureDriver(compose)
        val context = support.context
        assertEquals(37, context.applicationInfo.targetSdkVersion)
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK),
            "Prepare a denied LAN grant before starting instrumentation; revocation may kill the process",
        )
        val interfaceName = checkNotNull(arguments.getString("lanInterface"))
        val nativeInterface = checkNotNull(NetworkInterface.getByName(interfaceName)) { "Requested native interface is absent" }
        assertTrue(nativeInterface.isUp, "Requested native interface must be up")
        assertFalse(nativeInterface.isLoopback, "Requested interface must not be loopback")
        val address = nativeInterface.inetAddresses.asSequence().filterIsInstance<Inet4Address>()
            .single { it.isSiteLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        val deviceAddress = checkNotNull(address.hostAddress)
        // The address comes from the named interface above. HTTP identifies a bind by scoped IP and port.
        val nativeIp = NetworkAddress(address, interfaceName, InterfaceType.Other).ipKey
        val loopbackIp = NetworkAddress(InetAddress.getByName("127.0.0.1"), "lo", InterfaceType.Other).ipKey
        val addressFilter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv4),
            interfaceTypes = setOf(InterfaceType.Wifi, InterfaceType.Ethernet, InterfaceType.Other),
            categories = setOf(AddressCategory.Private, AddressCategory.Loopback),
        )

        MjpegLanPeerProtocol(support.instrumentation, context, arguments, deviceAddress, interfaceName).use { peer ->
            support.openHost(addressFilter).use { fixture ->
                val host = fixture.host
                val logo = support.placeholder
                val instance = assertNotNull(support.runningModule(host)).instanceId
                val nativeEndpointUrl = "http://$deviceAddress:${host.port}/"
                val permissionRequestText = context.getString(R.string.mjpeg_local_network_permission_request)
                val retryLabel = context.getString(R.string.mjpeg_server_retry_description, nativeEndpointUrl)
                val retry = SemanticsMatcher("Retry action: $retryLabel") { it.config.getOrNull(SemanticsActions.OnClick)?.label == retryLabel }
                MjpegMultipartConnection(host.port).use { loopback ->
                    assertFalse(RuntimePermission.LocalNetwork.isGranted(context))
                    val delivery = host.httpDeliveries.single()
                    fun nativeServer() = delivery.info.value.servers.firstOrNull {
                        it.ip == nativeIp && it.port == host.port
                    }

                    support.awaitHostCondition(host, "selected address and permission action") {
                        // More than one private interface can be visible. The action must follow this URL
                        // before the next address in the same list.
                        val rows = compose.onAllNodes(hasText("http://", substring = true) or hasText(permissionRequestText))
                            .fetchSemanticsNodes(atLeastOneRootRequired = false)
                        val addressIndex = rows.indexOfFirst { hasText(nativeEndpointUrl).matches(it) }
                        addressIndex >= 0 && rows.getOrNull(addressIndex + 1)?.let { hasText(permissionRequestText).matches(it) } == true &&
                                compose.onAllNodes(retry).fetchSemanticsNodes().isEmpty()
                    }
                    assertContentEquals(logo, loopback.nextFrame())
                    var originalLoopbackServer: HttpDelivery.ServerInfo? = null
                    var originalLoopbackClient: HttpDelivery.ClientInfo? = null
                    support.awaitHostCondition(host, "original loopback listener and multipart client") {
                        val info = delivery.info.value
                        val server = info.servers.singleOrNull {
                            it.ip == loopbackIp && it.port == host.port && it.state == HttpDelivery.ServerState.Listening
                        }
                        val client = info.clients.singleOrNull {
                            it.serverId == server?.id && it.format == HttpDelivery.MediaFormat.Mjpeg &&
                                    it.state == HttpDelivery.ClientInfo.State.Active
                        }
                        if (server != null && client != null) {
                            originalLoopbackServer = server
                            originalLoopbackClient = client
                            true
                        } else false
                    }
                    val loopbackServerId = assertNotNull(originalLoopbackServer).id
                    val client = assertNotNull(originalLoopbackClient)
                    assertContentEquals(logo, support.requestJpeg(host.port))
                    assertNull(nativeServer(), "Native listener was planned before permission")
                    peer.exchange("denied", host.port, logo)
                    assertNull(nativeServer(), "Native listener was planned during denial")
                    assertContentEquals(logo, support.requestJpeg(host.port), "The denied-phase peer probe must not disrupt loopback")

                    support.instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK)
                    support.awaitHostCondition(host, "fresh grant and native listener admission") {
                        val server = nativeServer()
                        RuntimePermission.LocalNetwork.isGranted(context) && server?.state == HttpDelivery.ServerState.Listening &&
                                compose.onAllNodesWithText(nativeEndpointUrl).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() &&
                                compose.onAllNodesWithText(permissionRequestText).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() &&
                                canConnectToDeviceAddress(deviceAddress, host.port)
                    }
                    val grantObservedAt = SystemClock.elapsedRealtime()
                    var postGrantSample: HttpDelivery.Info? = null
                    support.awaitHostCondition(host, "fresh post-grant client sample") {
                        val info = delivery.info.value
                        if (info.sampledAtElapsedRealtimeMillis > grantObservedAt) {
                            postGrantSample = info
                            true
                        } else false
                    }
                    fun findOriginalLoopbackClient(info: HttpDelivery.Info): HttpDelivery.ClientInfo? {
                        if (info.servers.none { it.id == loopbackServerId && it.state == HttpDelivery.ServerState.Listening }) return null
                        return info.clients.singleOrNull {
                            it.id == client.id && it.serverId == loopbackServerId && it.ip == client.ip &&
                                    it.remotePort == client.remotePort && it.format == HttpDelivery.MediaFormat.Mjpeg &&
                                    it.state == HttpDelivery.ClientInfo.State.Active
                        }
                    }

                    val baselineSample = assertNotNull(postGrantSample)
                    val baselineClientBytes = assertNotNull(
                        findOriginalLoopbackClient(baselineSample),
                        "Original loopback response did not survive grant",
                    ).completedJpegBytes
                    assertContentEquals(logo, loopback.nextFrame())
                    // A retired response can finish at most its one acquired payload. More than
                    // one logo after this fresh sample requires further admission on this client.
                    support.awaitHostCondition(host, "fresh same-client progress after grant") {
                        val info = delivery.info.value
                        info.sampledAtElapsedRealtimeMillis > baselineSample.sampledAtElapsedRealtimeMillis &&
                                (findOriginalLoopbackClient(info)?.completedJpegBytes ?: -1) - baselineClientBytes > logo.size
                    }
                    // This same-device connection is readiness only; the peer receipt establishes external traffic.
                    peer.exchange("granted", host.port, logo)
                    assertContentEquals(logo, support.requestJpeg(host.port))
                    assertContentEquals(logo, loopback.nextFrame())
                    support.exitAndAssertResourcesReleased(host, loopback, instance)
                    assertTrue(
                        RuntimePermission.LocalNetwork.isGranted(context),
                        "Native teardown must be checked while LAN permission remains granted",
                    )
                    support.awaitHostCondition(host, "native listener closure after Exit") { !canConnectToDeviceAddress(deviceAddress, host.port) }
                    ServerSocket().use { socket ->
                        socket.reuseAddress = true
                        socket.bind(InetSocketAddress(address, host.port))
                    }
                }
            }
        }
        // The external runner attempts to revoke the grant during cleanup after observing the denied phase.
    }

    private fun canConnectToDeviceAddress(address: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(address, port), 250) }
        true
    } catch (_: java.io.IOException) {
        false
    }
}

/** Test-only, nonce-bound coordination through instrumentation status and private run-as files. */
private class MjpegLanPeerProtocol(
    private val instrumentation: Instrumentation,
    context: Context,
    arguments: Bundle,
    private val deviceAddress: String,
    private val interfaceName: String,
) : Closeable {
    private val runId = checkNotNull(arguments.getString("lanRunId"))
    private val topology = checkNotNull(arguments.getString("lanTopology"))
    private val packageName = context.packageName
    private val receiptDirectory: File

    init {
        require(runId.matches(Regex("[a-f0-9]{32}"))) { "Invalid external-peer run ID" }
        require(topology in setOf("emulator-console", "direct")) { "Unsupported external-peer topology" }
        receiptDirectory = File(context.cacheDir, "mjpeg-lan-peer-$runId")
        check(receiptDirectory.mkdir()) { "External-peer run directory already exists" }
    }

    fun exchange(phase: String, devicePort: Int, expectedJpeg: ByteArray) {
        require(phase in setOf("denied", "granted"))
        val expectedSha256 = MessageDigest.getInstance("SHA-256").digest(expectedJpeg)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val receiptFile = File(receiptDirectory, "$phase.json")
        check(!receiptFile.exists()) { "Peer phase already has a receipt" }
        val probeRequest = JSONObject()
            .put("version", 1)
            .put("runId", runId)
            .put("phase", phase)
            .put("topology", topology)
            .put("packageName", packageName)
            .put("deviceAddress", deviceAddress)
            .put("interfaceName", interfaceName)
            .put("devicePort", devicePort)
            .put("expectedSha256", expectedSha256)
            .put("expectedBytes", expectedJpeg.size)
            .put("receiptPath", "cache/${receiptDirectory.name}/$phase.json")
        instrumentation.sendStatus(0, Bundle().apply { putString("mjpegLanPeer", probeRequest.toString()) })

        val deadline = SystemClock.elapsedRealtime() + 45_000
        runBlocking {
            while (!receiptFile.isFile && SystemClock.elapsedRealtime() < deadline) delay(50.milliseconds)
        }
        check(SystemClock.elapsedRealtime() < deadline && receiptFile.isFile) { "No timely external-peer receipt for $phase; run the LAN peer runner" }
        check(receiptFile.length() in 1L..16_384L) { "Invalid external-peer receipt size" }
        val probeReceipt = JSONObject(receiptFile.readText())
        check(probeReceipt.getInt("version") == 1 && probeReceipt.getString("runId") == runId && probeReceipt.getString("phase") == phase) {
            "Stale or mismatched external-peer receipt"
        }
        check(probeReceipt.getString("topology") == topology && probeReceipt.getString("deviceAddress") == deviceAddress && probeReceipt.getInt("devicePort") == devicePort) {
            "External-peer receipt targets another endpoint"
        }
        check(probeReceipt.getString("interfaceName") == interfaceName) { "Peer used another network interface" }
        check(probeReceipt.getBoolean("passed")) { "External peer failed $phase: ${probeReceipt.optString("error")}" }
        check(probeReceipt.getBoolean("probePerformed")) { "Peer did not perform an HTTP probe" }
        if (phase == "denied") {
            check(probeReceipt.getString("result") == "unreachable") { "Denied LAN endpoint answered an external request" }
        } else {
            check(probeReceipt.getString("jpegSha256") == expectedSha256 && probeReceipt.getString("multipartSha256") == expectedSha256) {
                "External peer received different JPEG or multipart bytes"
            }
            check(probeReceipt.getInt("jpegBytes") == expectedJpeg.size && probeReceipt.getInt("multipartBytes") == expectedJpeg.size) {
                "External peer received incomplete JPEG or multipart bytes"
            }
        }
    }

    override fun close() {
        check(receiptDirectory.deleteRecursively()) { "Could not remove external-peer coordination files" }
    }
}
