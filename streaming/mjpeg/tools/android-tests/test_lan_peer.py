"""Local HTTP and console checks; no adb, Android device, or emulator is used."""

import hashlib
import importlib.util
import io
import json
import pathlib
import socket
import tempfile
import threading
import time
import unittest
from contextlib import contextmanager, redirect_stdout
from types import SimpleNamespace
from unittest import mock

module_spec = importlib.util.spec_from_file_location("lan_peer", pathlib.Path(__file__).with_name("lan_peer.py"))
lan_peer = importlib.util.module_from_spec(module_spec)
module_spec.loader.exec_module(lan_peer)
JPEG_BYTES = b"\xff\xd8" + b"x" * 96 + b"\xff\xd9"
JPEG_SHA256 = hashlib.sha256(JPEG_BYTES).hexdigest()


@contextmanager
def http_peer(mode):
    stop = threading.Event()
    requested = threading.Event()
    disconnected = threading.Event()
    progressed = threading.Event()
    errors = []
    paths = []
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(0.1)
    port = listener.getsockname()[1]

    def serve():
        try:
            while not stop.is_set():
                try:
                    connection, _ = listener.accept()
                except TimeoutError:
                    continue
                with connection:
                    connection.settimeout(2)
                    headers = b""
                    while b"\r\n\r\n" not in headers:
                        block = connection.recv(4096)
                        if not block:
                            break
                        headers += block
                    if not headers:
                        continue
                    paths.append(headers.split(b" ", 2)[1])
                    requested.set()
                    if mode == "http_error":
                        connection.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
                        continue
                    if mode == "disconnect":
                        continue
                    if mode == "partial_disconnect":
                        connection.sendall(b"HTTP/1.")
                        continue
                    if mode in ("idle", "stalled_status"):
                        if mode == "stalled_status":
                            connection.sendall(b"HTTP/1.1 403 Forbidden\r\n")
                        connection.settimeout(0.1)
                        while not stop.is_set():
                            try:
                                if not connection.recv(1):
                                    disconnected.set()
                                    break
                            except TimeoutError:
                                continue
                            except ConnectionResetError:
                                # Rejecting the first byte can close a socket with unread data.
                                disconnected.set()
                                break
                        continue
                    if paths[-1] == b"/jpeg":
                        connection.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " +
                                           str(len(JPEG_BYTES)).encode() + b"\r\n\r\n")
                        if mode == "trickle":
                            try:
                                for index, byte in enumerate(JPEG_BYTES):
                                    if stop.wait(0.06):
                                        break
                                    connection.sendall(bytes([byte]))
                                    if index == 2:
                                        progressed.set()
                            except (BrokenPipeError, ConnectionResetError):
                                disconnected.set()
                        else:
                            connection.sendall(JPEG_BYTES)
                    else:
                        payload = JPEG_BYTES
                        if mode == "wrong_digest":
                            payload = payload[:2] + b"y" + payload[3:]
                        if mode == "truncated":
                            payload = payload[:-8]
                        delimiter = {
                            "truncated": b"",
                            "wrong_end": b"XX",
                            "missing_boundary": b"\r\n",
                            "partial_boundary": b"\r\n--fra",
                            "wrong_boundary": b"\r\n--other\r\n",
                            "closing_boundary": b"\r\n--frame--\r\n",
                        }.get(mode, b"\r\n--frame\r\n")
                        body = (b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " +
                                str(len(JPEG_BYTES)).encode() + b"\r\n\r\n" + payload + delimiter)
                        if mode == "leading_blank_line":
                            body = b"\r\n" + body
                        connection.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n" + body)
        except Exception as failure:
            errors.append(failure)

    worker = threading.Thread(target=serve)
    worker.start()
    try:
        yield SimpleNamespace(port=port, paths=paths, requested=requested, disconnected=disconnected, progressed=progressed)
    finally:
        stop.set()
        worker.join(timeout=2)
        listener.close()
        if worker.is_alive():
            raise AssertionError("Local peer thread did not stop")
        if errors:
            raise AssertionError(f"Local peer failed: {errors}")


def probe_request(port, phase="granted"):
    return {"phase": phase, "deviceAddress": "127.0.0.1", "devicePort": port,
            "expectedBytes": len(JPEG_BYTES), "expectedSha256": JPEG_SHA256}


class LanPeerHttpProbeTest(unittest.TestCase):
    def test_granted_phase_returns_matching_jpeg_and_multipart_payload_receipts(self):
        with http_peer("normal") as peer:
            result = lan_peer.run_probe_with_deadline("127.0.0.1", peer.port, probe_request(peer.port), time.monotonic() + 5)
            self.assertEqual([b"/jpeg", b"/mjpeg"], peer.paths)
            self.assertEqual({"jpegBytes": len(JPEG_BYTES), "jpegSha256": JPEG_SHA256,
                              "multipartBytes": len(JPEG_BYTES), "multipartSha256": JPEG_SHA256}, result)

    def test_denied_phase_reports_disconnected_http_endpoint_as_unreachable(self):
        with http_peer("disconnect") as peer:
            result = lan_peer.run_probe_with_deadline("127.0.0.1", peer.port, probe_request(peer.port, "denied"), time.monotonic() + 5)
            self.assertEqual([b"/jpeg"], peer.paths)
            self.assertEqual("unreachable", result["result"])
            self.assertTrue(result["failure"])

    def test_denied_phase_accepts_a_refused_connection(self):
        # Some hosts silently drop connections to a reserved, non-listening port.
        with mock.patch.object(socket, "create_connection", side_effect=ConnectionRefusedError) as connect:
            result = lan_peer.probe_endpoint("127.0.0.1", 5678, probe_request(5678, "denied"))
            connect.assert_called_once()
            self.assertEqual({"result": "unreachable", "failure": "ConnectionRefusedError"}, result)

    def test_denied_phase_accepts_a_timeout_without_response_bytes(self):
        with http_peer("idle") as peer:
            result = lan_peer.probe_endpoint("127.0.0.1", peer.port, probe_request(peer.port, "denied"))
            self.assertEqual([b"/jpeg"], peer.paths)
            self.assertEqual({"result": "unreachable", "failure": "TimeoutError"}, result)
            self.assertTrue(peer.disconnected.wait(2))

    def test_denial_requires_no_response_bytes_even_if_headers_never_complete(self):
        for mode in ("http_error", "partial_disconnect", "stalled_status"):
            with self.subTest(mode=mode), http_peer(mode) as peer:
                with self.assertRaisesRegex(AssertionError, "Denied LAN endpoint returned response bytes"):
                    lan_peer.probe_endpoint("127.0.0.1", peer.port, probe_request(peer.port, "denied"))
                self.assertEqual([b"/jpeg"], peer.paths)

    def test_valid_snapshot_cannot_mask_bad_multipart_body(self):
        for mode, reason in (
            ("wrong_digest", "JPEG differs"),
            ("wrong_end", "terminator"),
            ("truncated", "terminator"),
            ("leading_blank_line", "boundary differs"),
            ("missing_boundary", "header line"),
            ("partial_boundary", "header line"),
            ("wrong_boundary", "next multipart boundary"),
            ("closing_boundary", "next multipart boundary"),
        ):
            with self.subTest(mode=mode), http_peer(mode) as peer:
                with self.assertRaisesRegex(AssertionError, reason):
                    lan_peer.probe_endpoint("127.0.0.1", peer.port, probe_request(peer.port))
                self.assertEqual([b"/jpeg", b"/mjpeg"], peer.paths)

    def assert_http_probe_deadline(self, mode):
        with http_peer(mode) as peer:
            # Allow interpreter startup while still expiring before the socket timeout or full trickle.
            start = time.monotonic()
            with self.assertRaisesRegex(TimeoutError, "absolute deadline"):
                lan_peer.run_probe_with_deadline("127.0.0.1", peer.port, probe_request(peer.port), start + 2)
            self.assertLess(time.monotonic() - start, 5)
            self.assertTrue(peer.requested.is_set(), "The phase must reach its blocking HTTP read")
            if mode == "trickle":
                self.assertTrue(peer.progressed.is_set(), "The probe must receive multiple writes before timeout")
            self.assertTrue(peer.disconnected.wait(2), "The timed-out probe must close its socket")

    def test_idle_http_response_is_interrupted_by_probe_deadline(self):
        self.assert_http_probe_deadline("idle")

    def test_progressing_jpeg_response_cannot_extend_probe_deadline(self):
        self.assert_http_probe_deadline("trickle")


class EmulatorConsoleTest(unittest.TestCase):
    def create_console_pair(self):
        client, peer = socket.socketpair()
        self.addCleanup(client.close)
        self.addCleanup(peer.close)
        peer.settimeout(0.25)
        console = lan_peer.EmulatorConsole.__new__(lan_peer.EmulatorConsole)
        console.socket = client
        return console, peer

    def test_authentication_and_close_preserve_console_protocol(self):
        console, peer = self.create_console_pair()
        peer.sendall(b"Android Console: Authentication required\r\nOK\r\nOK\r\n")
        with mock.patch.object(lan_peer.socket, "create_connection", return_value=console.socket), \
                mock.patch.object(lan_peer.pathlib.Path, "read_text", return_value="test-token\n"):
            authenticated = lan_peer.EmulatorConsole(5554, time.monotonic() + 1)
        with peer.makefile("rb") as commands:
            self.assertEqual(b"auth test-token\n", commands.readline())
        authenticated.close()
        self.assertEqual(b"", peer.recv(1))

    def assert_console_response_deadline(self, payload):
        console, peer = self.create_console_pair()
        stop = threading.Event()
        progressing = threading.Event()
        errors = []

        def send():
            try:
                for index in range(60):
                    peer.sendall(payload)
                    if index == 2:
                        progressing.set()
                    if stop.wait(0.04):
                        return
                peer.sendall(b"\nOK\n")
            except (BrokenPipeError, ConnectionResetError) as failure:
                if not stop.is_set():
                    errors.append(failure)
            except Exception as failure:
                errors.append(failure)
            finally:
                peer.close()

        worker = threading.Thread(target=send, daemon=True)
        worker.start()
        try:
            self.assertTrue(progressing.wait(2), "Peer must make progress before the response budget starts")
            start = time.monotonic()
            with self.assertRaisesRegex(TimeoutError, "console response exceeded its absolute deadline"):
                console._read_response(start + 0.25)
            self.assertLess(time.monotonic() - start, 1.5)
        finally:
            stop.set()
            console.close()
            worker.join(timeout=2)
            self.assertFalse(worker.is_alive(), "Console peer thread did not stop")
            self.assertFalse(errors, f"Console peer failed: {errors}")

    def test_partial_line_cannot_extend_the_console_response_deadline(self):
        self.assert_console_response_deadline(b"x")

    def test_complete_lines_share_the_console_response_deadline(self):
        self.assert_console_response_deadline(b"progress\n")

    def test_cleanup_command_can_use_a_fresh_budget_after_outer_deadline(self):
        console, peer = self.create_console_pair()
        with self.assertRaisesRegex(TimeoutError, "absolute deadline"):
            console.send_command("redir add tcp:1234:5678", time.monotonic() - 1)
        peer.sendall(b"OK\r\n")
        self.assertEqual("OK", console.send_command("redir del tcp:1234", time.monotonic() + 1))
        with peer.makefile("rb") as commands:
            self.assertEqual(b"redir del tcp:1234\n", commands.readline())


class InstrumentationResultTest(unittest.TestCase):
    """Only the runner coordinates real threads here. No adb, emulator or remote endpoint is used."""

    package = "io.screenstream.mjpeg.test"
    test_class = "io.screenstream.mjpeg.MjpegStreamingModuleControllerLanPermissionTest"
    method = "localNetworkGrantAddsTheExternalEndpointWhileLoopbackSurvives"
    run_id = "a" * 32

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.args = SimpleNamespace(
            output=pathlib.Path(temporary.name), serial="emulator-5554", adb="test-adb",
            component=self.package + "/androidx.test.runner.AndroidJUnitRunner",
            topology="direct", interface="eth0", console_port=None,
        )
        self.evidence = self.args.output / self.run_id
        self.summary = self.evidence / "summary.json"
        self.process = mock.Mock(returncode=0)
        self.process.poll.return_value = 0
        self.commands = mock.Mock()
        self.console = mock.Mock()
        self.denied = {"result": "unreachable", "failure": "ConnectionRefusedError"}
        self.granted = {"jpegBytes": len(JPEG_BYTES), "jpegSha256": JPEG_SHA256,
                        "multipartBytes": len(JPEG_BYTES), "multipartSha256": JPEG_SHA256}
        self.probe = mock.Mock(side_effect=lambda host, port, request, deadline:
                               self.denied if request["phase"] == "denied" else self.granted)
        self.start = self.status(1)
        self.success = self.status(0)
        self.runner_end = "INSTRUMENTATION_CODE: -1\n"

    def status(self, code, method=method, test_class=test_class):
        return (f"INSTRUMENTATION_STATUS: class={test_class}\n"
                f"INSTRUMENTATION_STATUS: test={method}\n"
                f"INSTRUMENTATION_STATUS_CODE: {code}\n")

    def phase(self, phase, **changes):
        request = dict(probe_request(5678, phase), version=1, runId=self.run_id, packageName=self.package,
                       interfaceName=self.args.interface, topology=self.args.topology,
                       receiptPath=f"cache/mjpeg-lan-peer-{self.run_id}/{phase}.json")
        request.update(deviceAddress="10.0.2.15")
        request.update(changes)
        return f"INSTRUMENTATION_STATUS: mjpegLanPeer={json.dumps(request)}\nINSTRUMENTATION_STATUS_CODE: 0\n"

    def transcript(self):
        return self.start + self.phase("denied") + self.phase("granted") + self.success + self.runner_end

    def run_fixture(self, output):
        self.process.stdout = io.StringIO(output) if isinstance(output, str) else output
        with mock.patch.object(lan_peer.uuid, "uuid4", return_value=SimpleNamespace(hex=self.run_id)), \
                mock.patch.object(lan_peer.subprocess, "Popen", return_value=self.process) as launch, \
                mock.patch.object(lan_peer.subprocess, "run", self.commands), \
                mock.patch.object(lan_peer, "run_probe_with_deadline", self.probe), \
                mock.patch.object(lan_peer, "EmulatorConsole", return_value=self.console), \
                mock.patch.object(lan_peer.socket, "socket") as reservation, redirect_stdout(io.StringIO()):
            reservation.return_value.__enter__.return_value.getsockname.return_value = ("127.0.0.1", 1234)
            lan_peer.run_lan_test(self.args)
        command = launch.call_args.args[0]
        self.assertEqual(self.test_class, command[command.index("class") + 1])

    def test_both_phases_on_one_direct_endpoint_complete_before_grant_restoration(self):
        events = mock.Mock()
        events.attach_mock(self.process.wait, "wait")
        events.attach_mock(self.commands, "command")
        events.attach_mock(self.probe, "probe")
        self.run_fixture(self.transcript())
        self.assertTrue(self.process.stdout.closed)
        self.assertEqual(["probe", "command", "probe", "command", "wait", "command"],
                         [call[0] for call in events.mock_calls])
        for phase, result, command in zip(("denied", "granted"), (self.denied, self.granted), self.commands.call_args_list):
            self.assertIn("run-as", command.args[0])
            self.assertIn(f"mjpeg-lan-peer-{self.run_id}/{phase}.json", command.args[0][-1])
            receipt = json.loads(command.kwargs["input"])
            self.assertEqual(receipt, json.loads((self.evidence / f"{phase}-peer.json").read_text()))
            self.assertEqual(self.run_id, receipt["runId"])
            self.assertEqual(phase, receipt["phase"])
            self.assertTrue(receipt["probePerformed"])
            self.assertTrue(receipt["passed"])
            for key, value in result.items():
                self.assertEqual(value, receipt[key])
        self.assertEqual(["denied", "granted"], [call.args[2]["phase"] for call in self.probe.call_args_list])
        self.assertEqual([("10.0.2.15", 5678)] * 2, [call.args[:2] for call in self.probe.call_args_list])
        self.assertEqual(["pm", "revoke", self.package, lan_peer.LOCAL_NETWORK_PERMISSION], self.commands.call_args.args[0][-4:])
        self.assertEqual("direct", json.loads(self.summary.read_text())["topology"])

    def test_emulated_route_is_removed_before_success(self):
        self.args.topology = "emulator-console"
        self.args.console_port = 5554
        self.run_fixture(self.transcript())
        self.assertEqual([("127.0.0.1", 1234)] * 2, [call.args[:2] for call in self.probe.call_args_list])
        self.assertEqual(["redir add tcp:1234:5678", "redir del tcp:1234"],
                         [call.args[0] for call in self.console.send_command.call_args_list])
        self.console.close.assert_called_once()
        self.assertFalse(json.loads(self.summary.read_text())["physicalLan"])

    def test_console_setup_and_probe_share_time_for_the_device_receipt(self):
        self.args.topology = "emulator-console"
        self.args.console_port = 5554
        clock = mock.Mock()
        clock.monotonic.return_value = 100

        def add_redirection(command, deadline):
            if command.startswith("redir add"):
                clock.monotonic.return_value = 115

        self.console.send_command.side_effect = add_redirection
        with mock.patch.object(lan_peer, "time", clock):
            self.run_fixture(self.transcript())
        self.assertEqual(130, self.console.send_command.call_args_list[0].args[1])
        self.assertEqual([130, 145], [call.args[3] for call in self.probe.call_args_list])
        self.assertEqual([10, 10], [call.kwargs["timeout"] for call in self.commands.call_args_list[:2]])

    def test_failed_probe_reports_the_failure_to_the_device_before_cleanup(self):
        for phase, attempts in (("denied", ["denied"]), ("granted", ["denied", "granted"])):
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as output:
                self.args.output = pathlib.Path(output)
                evidence = self.args.output / self.run_id
                self.commands.reset_mock()
                self.probe.reset_mock()
                self.probe.side_effect = [self.denied] * (len(attempts) - 1) + [TimeoutError("probe expired")]
                with self.assertRaisesRegex(AssertionError, "TimeoutError: probe expired"):
                    self.run_fixture(self.transcript())
                self.assertEqual(attempts, [call.args[2]["phase"] for call in self.probe.call_args_list])
                write, stop, revoke = self.commands.call_args_list[-3:]
                self.assertIn("run-as", write.args[0])
                self.assertIn(f"mjpeg-lan-peer-{self.run_id}/{phase}.json", write.args[0][-1])
                receipt = json.loads(write.kwargs["input"])
                self.assertEqual(receipt, json.loads((evidence / f"{phase}-peer.json").read_text()))
                self.assertEqual(phase, receipt["phase"])
                self.assertFalse(receipt["passed"])
                self.assertFalse(receipt["probePerformed"])
                self.assertEqual("TimeoutError: probe expired", receipt["error"])
                self.assertIn("force-stop", stop.args[0])
                self.assertIn("revoke", revoke.args[0])
                self.assertFalse((evidence / "summary.json").exists())

    def test_invalid_arguments_are_rejected_before_launching_instrumentation(self):
        for changes, reason in (
            (dict(component="invalid"), "Invalid instrumentation component"),
            (dict(component="other.test/androidx.test.runner.AndroidJUnitRunner"), "Use only the library test APK"),
            (dict(console_port=5554), "Direct topology"),
            (dict(topology="emulator-console", console_port=5556), "Console port"),
            (dict(topology="emulator-console", console_port=5554, interface="wlan0"), "Console redirection targets"),
        ):
            with self.subTest(changes=changes), mock.patch.object(lan_peer.subprocess, "Popen") as launch:
                args = SimpleNamespace(**(vars(self.args) | changes))
                with self.assertRaisesRegex(AssertionError, reason):
                    lan_peer.run_lan_test(args)
                launch.assert_not_called()

    def assert_rejected(self, transcript, reason):
        with tempfile.TemporaryDirectory() as output:
            self.args.output = pathlib.Path(output)
            with self.assertRaisesRegex(AssertionError, reason):
                self.run_fixture(transcript)
            self.assertFalse((self.args.output / self.run_id / "summary.json").exists())

    def test_invalid_peer_requests_never_start_a_probe_or_write_a_receipt(self):
        for changes, reason in (
            (dict(version=2), "Stale peer request"),
            (dict(packageName="other.test"), "Unexpected package/topology"),
            (dict(topology="emulator-console"), "Unexpected package/topology"),
            (dict(interfaceName="wlan0"), "Unexpected native interface"),
            (dict(deviceAddress="127.0.0.1"), "nonloopback IPv4"),
            (dict(deviceAddress="169.254.1.1"), "nonloopback IPv4"),
            (dict(deviceAddress="fd00::1"), "nonloopback IPv4"),
            (dict(devicePort=0), "Invalid endpoint/fixture size"),
            (dict(devicePort=65536), "Invalid endpoint/fixture size"),
            (dict(expectedBytes=0), "Invalid endpoint/fixture size"),
            (dict(expectedBytes=lan_peer.MAX_JPEG_BYTES + 1), "Invalid endpoint/fixture size"),
            (dict(expectedSha256="g" * 64), "Invalid fixture digest"),
            (dict(receiptPath="cache/other.json"), "Unexpected private receipt path"),
        ):
            with self.subTest(changes=changes):
                self.commands.reset_mock()
                self.assert_rejected(self.start + self.phase("denied", **changes), reason)
                self.probe.assert_not_called()
                self.commands.assert_called_once()
                self.assertIn("force-stop", self.commands.call_args.args[0])

    def test_only_one_started_method_can_report_success(self):
        for name, start, end, reason in (
            ("unrelated method", self.start, self.status(0, "otherTest"), "Unexpected LAN test completion"),
            ("missing start", "", self.success, "Peer request outside"),
            ("duplicate start", self.start * 2, self.success, "Duplicate LAN test start"),
            ("duplicate completion", self.start, self.success * 2, "Unexpected LAN test completion"),
            ("other class", self.start, self.status(0, test_class="other.Class"), "Unexpected instrumentation result"),
            ("skipped", self.start, self.status(-3), "failed or was skipped"),
            ("failed", self.start, self.status(-2), "failed or was skipped"),
            ("peer codes alone", self.start, "", "Unexpected instrumentation result"),
        ):
            with self.subTest(name=name):
                self.assert_rejected(start + self.phase("denied") + self.phase("granted") + end + self.runner_end, reason)

    def test_both_phases_must_match_the_same_run_endpoint_and_fixture(self):
        denied = self.phase("denied")
        for name, phases, reason in (
            ("stale", self.phase("denied", runId="b" * 32) + self.phase("granted"), "Stale peer request"),
            ("reordered", self.phase("granted") + denied, "Unexpected peer phase order"),
            ("duplicate", denied * 2, "Unexpected peer phase order"),
            ("different address", denied + self.phase("granted", deviceAddress="10.0.2.16"), "Endpoint/fixture changed"),
            ("different port", denied + self.phase("granted", devicePort=5679), "Endpoint/fixture changed"),
            ("different image", denied + self.phase("granted", expectedSha256="0" * 64), "Endpoint/fixture changed"),
            ("missing grant", denied, "LAN test completed before both peer phases"),
        ):
            with self.subTest(name=name):
                self.assert_rejected(self.start + phases + self.success + self.runner_end, reason)

    def test_peer_phases_must_run_between_method_start_and_success(self):
        denied = self.phase("denied")
        granted = self.phase("granted")
        for name, transcript, reason in (
            ("before start", denied + self.start + granted + self.success + self.runner_end, "Peer request outside"),
            ("early success", self.start + self.success + denied + granted + self.runner_end, "completed before both"),
            ("before grant", self.start + denied + self.success + granted + self.runner_end, "completed before both"),
            ("early runner end", self.runner_end + self.start + denied + granted + self.success, "Unexpected instrumentation result"),
            ("duplicate runner end", self.transcript() + self.runner_end, "Unexpected instrumentation result"),
            ("conflicting result", self.transcript() + "INSTRUMENTATION_CODE: 0\n", "Unexpected instrumentation result"),
        ):
            with self.subTest(name=name):
                self.assert_rejected(transcript, reason)

    def test_unsuccessful_process_exit_prevents_summary_even_after_runner_success(self):
        self.process.returncode = 1
        with self.assertRaisesRegex(AssertionError, "did not complete"):
            self.run_fixture(self.transcript())
        self.assertFalse(self.summary.exists())

    def test_runner_must_finish_even_when_method_and_phases_succeeded(self):
        with self.assertRaisesRegex(AssertionError, "did not complete"):
            self.run_fixture(self.transcript().replace(self.runner_end, ""))
        self.assertFalse(self.summary.exists())

    def test_failed_method_stops_instrumentation_before_restoring_the_grant(self):
        self.process.poll.return_value = None
        events = mock.Mock()
        events.attach_mock(self.process, "process")
        events.attach_mock(self.commands, "command")
        with self.assertRaisesRegex(AssertionError, "failed or was skipped"):
            self.run_fixture(self.start + self.phase("denied") + self.status(-2))
        self.assertEqual(["process.terminate", "process.wait", "command", "command"],
                         [call[0] for call in events.mock_calls[-4:]])
        self.assertIn("force-stop", self.commands.call_args_list[-2].args[0])
        self.assertIn("revoke", self.commands.call_args_list[-1].args[0])
        self.assertFalse(self.summary.exists())

    def test_output_read_failure_after_last_status_survives_cleanup_failure(self):
        class BrokenOutput(io.StringIO):
            def __iter__(self):
                yield from iter(self.readline, "")
                raise OSError("lost output")

        def fail_revoke(command, **kwargs):
            if "revoke" in command:
                raise RuntimeError("failed revoke")

        self.commands.side_effect = fail_revoke
        with mock.patch("sys.stderr", new=io.StringIO()), self.assertRaisesRegex(OSError, "lost output"):
            self.run_fixture(BrokenOutput(self.transcript()))
        self.assertTrue(self.process.stdout.closed)
        self.assertIn("failed revoke", (self.evidence / "cleanup.json").read_text())
        self.assertFalse(self.summary.exists())

    def test_output_close_failure_prevents_summary(self):
        class BrokenClose(io.StringIO):
            def close(self):
                super().close()
                raise OSError("output close failed")

        with self.assertRaisesRegex(OSError, "output close failed"):
            self.run_fixture(BrokenClose(self.transcript()))
        self.assertFalse(self.summary.exists())

    def test_failed_redirection_cleanup_still_closes_console_and_revokes_grant(self):
        self.args.topology = "emulator-console"
        self.args.console_port = 5554
        self.console.send_command.side_effect = ["OK", OSError("redirect cleanup failed")]
        with self.assertRaisesRegex(RuntimeError, "redirect cleanup failed"):
            self.run_fixture(self.transcript())
        self.console.close.assert_called_once()
        self.assertIn("revoke", self.commands.call_args.args[0])
        self.assertFalse(self.summary.exists())

    def test_lost_redirection_reply_reports_unresolved_cleanup_without_deleting(self):
        self.args.topology = "emulator-console"
        self.args.console_port = 5554
        self.console.send_command.side_effect = TimeoutError("lost reply")
        with mock.patch("sys.stderr", new=io.StringIO()), self.assertRaisesRegex(TimeoutError, "lost reply"):
            self.run_fixture(self.transcript())
        self.console.send_command.assert_called_once_with("redir add tcp:1234:5678", mock.ANY)
        self.console.close.assert_called_once()
        self.assertIn("unresolved ownership of tcp:1234:5678", (self.evidence / "cleanup.json").read_text())
        self.assertIn("revoke", self.commands.call_args.args[0])
        self.assertFalse(self.summary.exists())

    def test_rejected_redirection_has_no_mapping_to_clean_up(self):
        self.args.topology = "emulator-console"
        self.args.console_port = 5554
        self.console.send_command.side_effect = lan_peer.ConsoleCommandRejected("rejected")
        with self.assertRaisesRegex(lan_peer.ConsoleCommandRejected, "rejected"):
            self.run_fixture(self.transcript())
        self.console.send_command.assert_called_once_with("redir add tcp:1234:5678", mock.ANY)
        self.console.close.assert_called_once()
        self.assertEqual([], json.loads((self.evidence / "cleanup.json").read_text())["errors"])
        self.assertFalse(self.summary.exists())


if __name__ == "__main__":
    unittest.main()
