import base64
import hashlib
import json
from types import SimpleNamespace
import unittest
from unittest import mock

from solopi_harness import android_harness


class AndroidHarnessTransportTests(unittest.TestCase):
    def setUp(self):
        self.adb = mock.Mock(control_package=android_harness.PACKAGE)
        self.transport = android_harness.AndroidHarness(self.adb)

    def test_reply_must_match_the_active_broadcast(self):
        payload = base64.b64encode(json.dumps({
            "protocolVersion": "1.0", "requestId": "another-request", "ok": True, "status": "completed",
        }).encode()).decode()
        wire = json.dumps({"protocolVersion": "1.0", "transportEncoding": "base64", "payload": payload})
        with self.assertRaises(android_harness.TransportError):
            android_harness.decode_reply(f'Broadcast completed: result=-1, data="{wire}"', "expected-request")

    def test_device_tools_validates_filtered_catalog(self):
        tool = {"name": "get_permission_status", "description": "Read permissions", "parameters": {}}
        response = {"ok": True, "status": "completed", "data": {"count": 1, "tools": [tool]}}
        self.transport._invoke = mock.Mock(return_value=response)
        self.assertEqual([tool], self.transport.device_tools("PERMISSION")["tools"])
        self.transport._invoke.assert_called_once_with({"op": "list_tools", "filter": "PERMISSION"}, 5)
        with self.assertRaises(android_harness.TransportError):
            self.transport.device_tools("network")
        response["data"]["count"] = 2
        with self.assertRaises(android_harness.TransportError):
            self.transport.device_tools()

    def test_device_diagnostics_use_fixed_read_only_tools_and_expected_result_types(self):
        variants = (
            ("permission-status", "get_permission_status", {"permissions": {"overlay": False}}),
            ("compatibility-status", "get_solopi_compatibility_status",
             {"capabilities": [], "dynamicCodePolicy": "unsigned_dynamic_code_rejected"}),
            ("network-restriction-status", "get_network_restriction_status",
             {"network_restriction": {"active": False}}),
        )
        for command, name, result in variants:
            with self.subTest(command=command):
                self.transport._invoke = mock.Mock(return_value={
                    "ok": True, "status": "completed", "data": {"tool": name, "result": result},
                })
                self.assertEqual({"success": True, **result}, self.transport.device_diagnostic(command))
                self.transport._invoke.assert_called_once_with(
                    {"op": "tool_call", "name": name, "arguments": {}}, 5,
                )
                self.transport._invoke.return_value["data"]["tool"] = "another_tool"
                with self.assertRaises(android_harness.TransportError):
                    self.transport.device_diagnostic(command)

    def test_missing_device_diagnostic_reports_unavailable(self):
        self.transport._invoke = mock.Mock(return_value={"ok": False, "status": "failed"})
        with self.assertRaises(android_harness.TransportError) as error:
            self.transport.device_diagnostic("permission-status")
        self.assertEqual("device_diagnostic_unavailable", error.exception.details["errorCode"])

    def test_poll_cannot_return_a_different_operation(self):
        self.transport._invoke = mock.Mock(side_effect=[
            {"requestId": "request-a", "ok": True, "status": "pending", "tool": "execute_solopi_scheme"},
            {"requestId": "poll", "query_request_id": "request-b", "tool": "execute_solopi_scheme",
             "ok": True, "status": "completed"},
        ])
        with self.assertRaises(android_harness.TransportError):
            self.transport.workflow("record", {"recordMode": "status"})
        self.assertEqual({"op": "cli_status", "queryRequestId": "request-a"}, self.transport._invoke.call_args.args[0])

    def test_evidence_path_and_bytes_are_verified(self):
        data = b'{"result":"verified"}'
        artifact = {
            "relative_path": "harness_exports/artifacts/host-owned.json",
            "byte_size": len(data), "sha256": hashlib.sha256(data).hexdigest(),
        }
        self.adb.exec_out.return_value = SimpleNamespace(returncode=0, stdout_bytes=data)
        self.assertEqual(data, self.transport.read_artifact(artifact, 128))
        self.adb.exec_out.assert_called_once_with([
            "content", "read", "--uri", "content://com.alipay.pi.evidence/harness_exports/artifacts/host-owned.json",
        ], timeout=120)
        self.adb.exec_out.reset_mock()
        with self.assertRaises(android_harness.TransportError):
            self.transport.read_artifact({**artifact, "relative_path": "harness_exports/artifacts/../other.json"}, 128)
        self.adb.exec_out.assert_not_called()
        self.adb.exec_out.return_value = SimpleNamespace(returncode=0, stdout_bytes=b"x" * len(data))
        with self.assertRaises(android_harness.TransportError):
            self.transport.read_artifact(artifact, 128)


if __name__ == "__main__":
    unittest.main()
