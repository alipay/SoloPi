"""Host transport for the protected SoloPiHarness Android CLI."""

from __future__ import annotations

import base64
import hashlib
import json
import re
import time
import uuid
from urllib.parse import urlencode


PACKAGE = "com.alipay.pi"
PROTOCOL_VERSION = "1.0"
WORKFLOW_PROTOCOL_VERSION = "2.0"
WORKFLOW_TOOL = "execute_solopi_scheme"
MAX_COMMAND_BYTES = 256 * 1024
MAX_JSON_BYTES = 8 * 1024 * 1024
MAX_IMAGE_BYTES = 16 * 1024 * 1024
ACTION = PACKAGE + ".CLI"
COMPONENT = PACKAGE + "/.cli.CliReceiver"
WORKFLOWS = frozenset({
    "record", "replay", "performance", "config", "status", "stress",
    "screen-record", "history", "video-analysis", "scan", "plugin", "harness", "agent",
})
DEVICE_DIAGNOSTICS = {
    "permission-status": ("get_permission_status", {"permissions": dict}),
    "compatibility-status": ("get_solopi_compatibility_status", {"capabilities": list, "dynamicCodePolicy": str}),
    "network-restriction-status": ("get_network_restriction_status", {"network_restriction": dict}),
}
REPLY = re.compile(r'^Broadcast completed: result=-?\d+, data="(\{[^\\\r\n]+\})"(?:, extras:.*)?$', re.M)
SHA256 = re.compile(r"[0-9a-f]{64}")
JSON_ARTIFACT = re.compile(r"harness_exports/artifacts/[A-Za-z0-9_-][A-Za-z0-9._-]{0,119}\.json")
AGENT_SESSION = r"agent-session-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
IMAGE_ARTIFACT = re.compile(r"harness_exports/agent/" + AGENT_SESSION + r"/observation-[a-zA-Z0-9_-]+\.png")
PERFORMANCE_ARCHIVE = re.compile(r"harness_exports/history-performance/performance-[0-9]+\.zip")
VIDEO_ARTIFACT = re.compile(r"harness_exports/artifacts/[A-Za-z0-9_-][A-Za-z0-9._-]{0,119}\.mp4")
RECORDING_PATH = re.compile(
    r"(?:/storage/emulated/0/Android/data/com\.alipay\.pi/files/Movies/screen-recordings|"
    r"/data/(?:user/0|data)/com\.alipay\.pi/files/screen_recordings/videos)"
    r"/recording-([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\.mp4"
)
CASE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
STAGE_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
CASE_BYTES = 2 * 1024 * 1024
STAGE_CHUNK = 48 * 1024

# Scope direct case imports to the fixed device operations and assertions used
# by recording and deterministic replay. Other tools can run inside the app UI.
REPLAY_TOOLS = frozenset({
    "phone_open_app", "phone_click", "phone_click_element", "phone_click_if_exists",
    "phone_long_click", "phone_focus_element", "phone_multi_click", "phone_input_text",
    "phone_scroll", "phone_swipe", "phone_gesture", "phone_pinch", "phone_press_back",
    "phone_press_home", "phone_press_recents", "phone_wait", "phone_wait_for_element",
    "phone_reveal_and_wait_for_element", "phone_find_image", "phone_click_image",
    "phone_wait_for_image", "phone_assert_image", "phone_assert_toast", "phone_find_element",
    "phone_get_element_text", "phone_hide_keyboard", "phone_hide_keyboard_if_visible",
    "phone_recorded_multi_touch", "phone_input_text_at", "phone_screenshot",
})


def valid_case_id(value):
    return ((type(value) is int and value > 0)
            or (isinstance(value, str) and CASE_ID.fullmatch(value) is not None))


def validate_case_steps(steps):
    if not isinstance(steps, list) or not 1 <= len(steps) <= 2000:
        raise CliError("SoloPiHarness 用例必须包含 1 至 2000 个步骤")
    for index, step in enumerate(steps):
        if (not isinstance(step, dict) or not isinstance(step.get("toolName"), str)
                or step["toolName"] not in REPLAY_TOOLS
                or not isinstance(step.get("arguments", {}), dict)
                or (step.get("assertion") is not None and (
                    not isinstance(step["assertion"], dict)
                    or step["assertion"].get("type") not in
                    {"element_exists", "element_gone", "text_contains", "text_matches"}
                ))):
            raise CliError("SoloPiHarness 用例包含 CLI 未支持的操作或断言",
                           errorCode="unsupported_case_step", stepIndex=index)


def _normalize_agent_observation(observation):
    if not isinstance(observation, dict):
        return
    page = observation.get("page")
    if not isinstance(page, dict) or not isinstance(page.get("root"), dict):
        return
    # Preserve the APK's observation ID and signatures. Adapt only the field
    # names and tree shape consumed by the host's existing selectors and oracles.
    root = page["root"]
    package = page.get("packageName")
    stack = [root]
    while stack:
        node = stack.pop()
        node["packageName"] = package
        node["nodeBound"] = node.get("bounds")
        for field in ("visible", "enabled", "clickable", "longClickable", "scrollable", "password", "editable"):
            aliases = {"visible": "isVisibleToUser", "password": "isPassword"}
            node[aliases.get(field, "is" + field.capitalize())] = node.get(field)
        children = node.get("children")
        if isinstance(children, list):
            stack.extend(child for child in children if isinstance(child, dict))
    page["children"] = [root]
    for field in ("windowId", "windows", "rotation"):
        if field in page:
            observation[field] = page[field]
    image = observation.get("screenshotArtifact")
    if isinstance(image, dict):
        observation["screenWidth"] = image.get("width")
        observation["screenHeight"] = image.get("height")


class CliError(Exception):
    def __init__(self, message, exit_code=3, **details):
        super().__init__(message)
        self.exit_code = exit_code
        self.details = details


class TransportError(CliError):
    def __init__(self, message, code="android_harness_protocol_error", exit_code=4):
        super().__init__(message, exit_code, errorCode=code)


def decode_reply(stdout, request_id):
    match = REPLY.search(stdout)
    if not match or len(match[1]) > MAX_JSON_BYTES:
        raise TransportError("SoloPiHarness 未返回受保护的 ADB 回执")
    try:
        wire = json.loads(match[1])
        if wire.get("protocolVersion") != PROTOCOL_VERSION or wire.get("transportEncoding") != "base64":
            raise ValueError
        raw = base64.b64decode(wire["payload"], validate=True)
        response = json.loads(raw)
        if (not isinstance(response, dict) or response.get("protocolVersion") != PROTOCOL_VERSION
                or response.get("requestId") != request_id or type(response.get("ok")) is not bool
                or response.get("status") not in {"alive", "pending", "completed", "failed"}):
            raise ValueError
        return response
    except (AttributeError, KeyError, TypeError, ValueError) as exc:
        raise TransportError("SoloPiHarness ADB 回执格式或请求标识不匹配") from exc


class AndroidHarness:
    """Use the APK's ordered receiver without a forwarded port or foreground launch."""

    def __init__(self, adb, request_timeout=5):
        if adb.control_package != PACKAGE:
            raise TransportError("请选择包名 com.alipay.pi 的 SoloPiHarness", "control_identity_mismatch")
        self.adb = adb
        self.request_timeout = request_timeout
        self.requests = 0
        self.polls = 0

    def _invoke(self, command, timeout):
        request_id = "host-" + uuid.uuid4().hex
        data = json.dumps({
            **command, "requestId": request_id, "protocolVersion": PROTOCOL_VERSION,
        }, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if len(data) > MAX_COMMAND_BYTES:
            raise TransportError("SoloPiHarness ADB 请求超出大小限制", "command_too_large", 3)
        # Code security: only a fixed component and a Base64 argument cross the shell.
        arguments = [
            "am", "broadcast", "--user", "0", "-n", COMPONENT, "-a", ACTION,
            "--es", "command_b64", base64.b64encode(data).decode("ascii"),
        ]
        flags = ["--receiver-foreground", "--receiver-include-background", "--allow-background-activity-starts"]
        try:
            result = self.adb.shell([*arguments[:2], *flags, *arguments[2:]], timeout=timeout)
            if result.returncode and "Unknown option" in result.stdout + result.stderr:
                # The old Activity Manager rejected dispatch during flag parsing.
                result = self.adb.shell(arguments, timeout=timeout)
        except CliError as exc:
            # CommandRunner's diagnostic argv can contain the full encoded request.
            raise TransportError("SoloPiHarness ADB 请求中断，操作结果待核对",
                                 "adb_request_interrupted", exc.exit_code) from None
        if result.returncode or "Permission Denial" in result.stdout + result.stderr:
            raise TransportError("无法调用 SoloPiHarness 的 ADB 接口", "adb_request_failed")
        self.requests += 1
        return decode_reply(result.stdout, request_id)

    def require_identity(self, timeout):
        health = self._invoke({"op": "health"}, timeout)
        data = health.get("data")
        if (health["ok"] is not True or health["status"] != "alive"
                or not isinstance(data, dict) or data.get("package") != PACKAGE
                or type(data.get("versionCode")) is not int or data["versionCode"] < 2):
            raise TransportError("请选择 SoloPiHarness 2.0.0 或兼容版本", "control_identity_mismatch")

    def _operation(self, command, timeout, *, wait=True):
        deadline = time.monotonic() + timeout
        response = self._invoke(command, timeout)
        operation_id = response["requestId"]
        operation = command.get("name", command["op"])
        if response["status"] == "pending" and (
                not response["ok"] or response.get("operation", response.get("tool")) != operation):
            raise TransportError("SoloPiHarness 待处理回执不匹配")
        while wait and response["status"] == "pending":
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TransportError("SoloPiHarness 回执超时", "adb_receipt_timeout", 124)
            self.polls += 1
            response = self._invoke({"op": "cli_status", "queryRequestId": operation_id}, remaining)
            if response.get("query_request_id") != operation_id:
                raise TransportError("SoloPiHarness 异步回执的请求标识不匹配")
            if response.get("tool") != operation:
                raise TransportError("SoloPiHarness 操作回执不匹配")
            if response["status"] == "pending":
                time.sleep(min(0.1, max(0, deadline - time.monotonic())))
        return response

    def device_tools(self, name_filter=None):
        command = {"op": "list_tools"}
        if name_filter is not None:
            if not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", name_filter):
                raise CliError("工具过滤词必须是 1 至 64 个字母、数字、下划线或连字符", 3)
            command["filter"] = name_filter
        response = self._invoke(command, self.request_timeout)
        data = response.get("data", {})
        tools = data.get("tools") if isinstance(data, dict) else None
        if (not response["ok"] or response["status"] != "completed" or not isinstance(tools, list)
                or type(data.get("count")) is not int or data["count"] != len(tools)
                or any(not isinstance(tool, dict) or not isinstance(tool.get("name"), str)
                       or not isinstance(tool.get("description"), str)
                       or not isinstance(tool.get("parameters"), dict)
                       or (name_filter is not None and name_filter.lower() not in tool["name"].lower())
                       for tool in tools)):
            raise TransportError("SoloPiHarness 工具目录回执无效")
        return {"success": True, "count": len(tools), "tools": tools}

    def device_diagnostic(self, command):
        tool, fields = DEVICE_DIAGNOSTICS[command]
        response = self._invoke({"op": "tool_call", "name": tool, "arguments": {}}, self.request_timeout)
        if not response["ok"]:
            raise TransportError("当前 SoloPiHarness 无法提供此项诊断，请检查设备版本和工具是否启用",
                                 "device_diagnostic_unavailable")
        data = response.get("data")
        if not isinstance(data, dict) or data.get("tool") != tool:
            raise TransportError("SoloPiHarness 诊断回执与请求的工具不匹配")
        result = data.get("result")
        if (response["status"] != "completed" or not isinstance(result, dict)
                or result.get("success", True) is not True
                or any(not isinstance(result.get(field), kind) for field, kind in fields.items())):
            raise TransportError("SoloPiHarness 诊断回执格式无效")
        return {"success": True, **{field: result[field] for field in fields}}

    def workflow(self, action, params, timeout=30, *, wait=True):
        if action not in WORKFLOWS:
            raise TransportError("SoloPiHarness 工作流不受支持", "unsupported_workflow", 3)
        uri = f"solopi://startaction/{action}?{urlencode(params)}"
        if len(uri.encode("utf-8")) > 64 * 1024:
            raise TransportError("SoloPiHarness 工作流参数超出大小限制", "command_too_large", 3)
        value = self._tool_call(WORKFLOW_TOOL, {"uri": uri}, timeout, wait=wait)
        if value is None:
            return None
        if (value.get("action") != action or type(value.get("success")) is not bool
                or not isinstance(value.get("data"), dict) or not isinstance(value.get("status"), str)):
            raise TransportError("SoloPiHarness 工作流回执无效")
        data = dict(value["data"])
        if not value["success"]:
            data["errorCode"] = value.get("errorCode") or "android_workflow_failed"
            data["error"] = value.get("message") or "SoloPiHarness 工作流失败"
        data.setdefault("status", value["status"])
        data["success"] = value["success"]
        if action == "record" and data["success"]:
            self._record_state(data, value["status"])
        if action == "screen-record" and data["success"] and data.get("state") != "idle":
            self._screen_record_state(data)
        if action == "stress" and data["success"] and data.get("state") == "idle":
            data.update(cpuCount=0, cpuPercent=0, memory=0)
        if action in {"agent", "status"} and data["success"]:
            _normalize_agent_observation(data.get("observation"))
            receipt = data.get("receipt")
            if isinstance(receipt, dict):
                _normalize_agent_observation(receipt.get("settledObservation"))
            if action == "status":
                _normalize_agent_observation(data)
        return data

    @staticmethod
    def _screen_record_state(data):
        path = data.get("outputPath")
        if path is not None and (not isinstance(path, str) or not RECORDING_PATH.fullmatch(path)):
            raise TransportError("SoloPiHarness 录屏文件位置无效")
        # The new app stores recordings in its own directory.
        data["capturesRoot"] = (
            path.rsplit("/", 1)[0] if path is not None
            else f"/storage/emulated/0/Android/data/{PACKAGE}/files/Movies/screen-recordings"
        )
        started, finished = data.get("startedAt"), data.get("finishedAt")
        if type(started) is int and type(finished) is int:
            data["durationMs"] = max(0, finished - started)

    def _tool_call(self, tool, arguments, timeout, *, wait=True):
        response = self._operation({"op": "tool_call", "name": tool, "arguments": arguments}, timeout, wait=wait)
        if not wait and response["ok"] and response["status"] == "pending" and response.get("tool") == tool:
            return None
        field = "result" if response["ok"] else "error_details"
        result = response.get(field)
        if isinstance(result, dict) and result.get("externalized") is True:
            artifact = result.get("artifact")
            relative_path = artifact.get("relative_path") if isinstance(artifact, dict) else None
            artifact_id = response.get("query_request_id", response["requestId"])
            if (not isinstance(relative_path, str) or not JSON_ARTIFACT.fullmatch(relative_path)
                    or relative_path != f"harness_exports/artifacts/{artifact_id}.json"):
                raise TransportError("SoloPiHarness 工作流证据标识无效")
            try:
                result = json.loads(self.read_artifact(artifact, MAX_JSON_BYTES))
            except (UnicodeError, ValueError) as exc:
                raise TransportError("SoloPiHarness 工作流证据格式无效") from exc
        if not isinstance(result, dict) or result.get("success") is not response["ok"]:
            raise TransportError("SoloPiHarness 工具回执无效")
        return result

    def get_case(self, case_id, name, fingerprint, timeout):
        if not valid_case_id(case_id):
            raise TransportError("SoloPiHarness 用例标识无效")
        result = self._tool_call("get_test_case", {"case": case_id}, timeout)
        if (not result["success"] or result.get("id") != case_id
                or result.get("name") != name or result.get("fingerprint") != fingerprint):
            raise TransportError("SoloPiHarness 用例版本已变化")
        return result

    def export_recording(self, path, size):
        match = RECORDING_PATH.fullmatch(path) if isinstance(path, str) else None
        if not match:
            raise TransportError("SoloPiHarness 未返回本次录屏的位置")
        recording_id = match[1]
        response = self._tool_call("export_screen_recording", {"recording_id": recording_id}, 60)
        artifact = response.get("artifact")
        if (not response["success"] or response.get("data", {}).get("recording_id") != recording_id
                or not isinstance(artifact, dict) or artifact.get("byte_size") != size
                or artifact.get("media_type") != "video/mp4"):
            raise TransportError("SoloPiHarness 录屏导出回执与本次会话不匹配")
        raw = self.read_artifact(artifact, 256 * 1024 * 1024)
        if len(raw) < 12 or raw[4:8] != b"ftyp":
            raise TransportError("SoloPiHarness 录屏文件不是有效的 MP4")
        return raw

    @staticmethod
    def _record_state(data, status):
        if status not in {"idle", "recording", "draft", "stopped"}:
            raise TransportError("SoloPiHarness 录制状态无效")
        started = data.get("startedAt")
        finished = data.get("stoppedAt")
        # `draft` remains owned until the same session successfully saves its case.
        data.update(kind="recording", state="stopping" if status == "draft" else status,
                    active=status in {"recording", "draft"}, recording=status == "recording",
                    terminal=status == "stopped", cancelledBeforeStart=False, targetPackage=data.get("targetApp"),
                    finishedAt=finished if status == "stopped" else None)
        if type(started) is int:
            data["durationMs"] = max(0, (finished if type(finished) is int else int(time.time() * 1000)) - started)

    def stage_case(self, document):
        raw = json.dumps(document, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if not 0 < len(raw) <= CASE_BYTES:
            raise CliError("SoloPiHarness 用例超过 2 MiB")
        digest = hashlib.sha256(raw).hexdigest()

        def stage(action, **fields):
            response = self._operation({"op": "stage_harness_import", "action": action, **fields}, 20)
            result = response.get("result")
            if not response["ok"] or not isinstance(result, dict):
                raise TransportError("SoloPiHarness 用例暂存失败", "case_staging_failed")
            return result

        upload = stage("begin", uploadId=uuid.uuid4().hex, sizeBytes=len(raw), sha256=digest)
        stage_id = upload.get("stageId")
        if not isinstance(stage_id, str) or not STAGE_ID.fullmatch(stage_id):
            raise TransportError("SoloPiHarness 用例暂存标识无效")
        try:
            if upload.get("offset") != 0 or upload.get("sizeBytes") != len(raw):
                raise TransportError("SoloPiHarness 用例暂存回执不匹配")
            for offset in range(0, len(raw), STAGE_CHUNK):
                chunk = raw[offset:offset + STAGE_CHUNK]
                receipt = stage("append", stageId=stage_id, offset=offset,
                                data=base64.b64encode(chunk).decode("ascii"))
                if receipt.get("stageId") != stage_id or receipt.get("offset") != offset + len(chunk):
                    raise TransportError("SoloPiHarness 用例分片回执不匹配")
            receipt = stage("commit", stageId=stage_id)
            path = receipt.get("path")
            # Code security: only the exact app-owned file named by our upload receipt is eligible.
            expected = rf"/storage/emulated/0/Android/data/{re.escape(PACKAGE)}/files/harness-import/staged-{stage_id}\.json"
            if (receipt.get("stageId") != stage_id or receipt.get("sizeBytes") != len(raw)
                    or receipt.get("sha256") != digest or not isinstance(path, str)
                    or not re.fullmatch(expected, path)):
                raise TransportError("SoloPiHarness 用例暂存文件不匹配")
            return path
        except (CliError, KeyboardInterrupt):
            try:
                stage("abort", stageId=stage_id)
            except CliError:
                pass
            raise

    def capabilities(self, timeout):
        self.require_identity(timeout)
        result = self.get("harness", {"type": "capabilities"}, timeout)
        if (result.get("success") is not True or result.get("packageName") != PACKAGE
                or result.get("protocolVersion") != WORKFLOW_PROTOCOL_VERSION):
            raise TransportError("SoloPiHarness 包名或工作流协议不匹配", "control_identity_mismatch")
        return result

    def read_artifact(self, artifact, limit):
        # Code security: Android limits the provider to DUMP callers and its own
        # canonical cache. The host also validates the receipt path and hash.
        path = artifact.get("relative_path")
        size, digest = artifact.get("byte_size"), artifact.get("sha256")
        if (not isinstance(path, str) or not any(
                pattern.fullmatch(path) for pattern in (JSON_ARTIFACT, IMAGE_ARTIFACT, PERFORMANCE_ARCHIVE, VIDEO_ARTIFACT))
                or type(size) is not int or not 0 < size <= limit
                or not isinstance(digest, str) or not SHA256.fullmatch(digest)):
            raise TransportError("SoloPiHarness 证据元数据无效")
        uri = f"content://{PACKAGE}.evidence/{path}"
        try:
            result = self.adb.exec_out(["content", "read", "--uri", uri], timeout=120)
        except CliError as exc:
            raise TransportError("读取 SoloPiHarness 证据超时", "artifact_read_interrupted", exc.exit_code) from None
        raw = result.stdout_bytes
        if result.returncode or len(raw) != size or hashlib.sha256(raw).hexdigest() != digest:
            raise TransportError("SoloPiHarness 证据长度或 SHA-256 不匹配")
        return raw

    def get(self, action, params, timeout=None):
        return self.workflow(action, params, timeout if timeout is not None else self.request_timeout)

    def close(self):
        # The broadcasts are independent and do not hold a socket or port.
        pass

    def summary(self):
        return {"mode": "adb-broadcast", "requests": self.requests, "polls": self.polls, "automaticRetries": 0}
