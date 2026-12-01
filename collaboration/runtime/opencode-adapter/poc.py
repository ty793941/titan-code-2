"""在隔离的 Git 工作区验证 OpenCode HTTP 接口。"""
import argparse
import base64
import json
import os
import secrets
import socket
import subprocess
import tempfile
import time
import uuid
from contextlib import contextmanager
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener

MARKER = "POC_SMOKE_OK"
USER = "opencode"


class Client:
    def __init__(self, port, workspace, password):
        self.url = f"http://127.0.0.1:{port}"
        self.workspace = workspace
        self.password = password
        self.opener = build_opener(ProxyHandler({}))

    def request(self, route, body=None, authenticated=True):
        headers = {}
        if authenticated:
            credential = base64.b64encode(f"{USER}:{self.password}".encode()).decode()
            headers["Authorization"] = f"Basic {credential}"
        if body is not None:
            headers["Content-Type"] = "application/json"
        query = urlencode({"directory": str(self.workspace)})
        return Request(
            f"{self.url}{route}?{query}",
            data=None if body is None else json.dumps(body).encode(),
            headers=headers,
        )

    def open(self, route, body=None, authenticated=True, timeout=5):
        return self.opener.open(self.request(route, body, authenticated), timeout=timeout)

    def get_json(self, route, body=None):
        with self.open(route, body) as response:
            data = response.read()
        return json.loads(data) if data else None


def event_frames(lines):
    event_id = None
    data = []
    for raw_line in lines:
        line = raw_line.decode().rstrip("\r\n")
        if not line:
            if data:
                yield event_id, json.loads("\n".join(data))
            event_id, data = None, []
        elif line.startswith("data:"):
            data.append(line[5:].removeprefix(" "))
        elif line.startswith("id:"):
            event_id = line[3:].removeprefix(" ")


def assistant_evidence(messages, prompt_id):
    for message in reversed(messages):
        info = message["info"]
        if info["role"] == "assistant" and info.get("parentID") == prompt_id:
            error = info.get("error")
            completed = any(
                part.get("type") == "text" and part.get("text", "").strip() == MARKER
                for part in message["parts"]
            )
            return {
                "id": info["id"],
                "completed": completed and error is None,
                "error": error.get("name", "unknown") if error else None,
            }
    return None


def workspace_config(ollama_port=None, model=None):
    config = {"permission": {"*": "deny"}, "autoupdate": False, "share": "disabled"}
    if ollama_port:
        model_id = model.split("/", 1)[1]
        config["provider"] = {
            "ollama": {
                "npm": "@ai-sdk/openai-compatible",
                "name": "Ollama",
                "options": {"baseURL": f"http://127.0.0.1:{ollama_port}/v1"},
                "models": {model_id: {
                    "name": model_id,
                    "tool_call": False,
                    "limit": {"context": 4096, "output": 32},
                    "options": {"temperature": 0},
                }},
            },
        }
        config["agent"] = {
            "build": {"prompt": "Follow the user instruction exactly. Output the requested text only."},
        }
    return config


def setup_workspace(path, ollama_port=None, model=None):
    path.mkdir()
    subprocess.run(["git", "init", "-q", str(path)], check=True)
    (path / "opencode.json").write_text(json.dumps(workspace_config(ollama_port, model)), encoding="utf-8")


@contextmanager
def server(binary, root, workspace, port, password):
    env = {"PATH": os.environ["PATH"]}
    for key in ("HTTPS_PROXY", "HTTP_PROXY", "NO_PROXY", "ALL_PROXY",
                "https_proxy", "http_proxy", "no_proxy", "all_proxy"):
        if key in os.environ:
            env[key] = os.environ[key]
    for key in ("CONFIG", "DATA", "CACHE", "STATE"):
        path = root / key.lower()
        path.mkdir(exist_ok=True)
        env[f"XDG_{key}_HOME"] = str(path)
    env.update({
        "HOME": str(root),
        "OPENCODE_SERVER_USERNAME": USER,
        "OPENCODE_SERVER_PASSWORD": password,
        "OPENCODE_DISABLE_AUTOUPDATE": "true",
        "OPENCODE_DISABLE_DEFAULT_PLUGINS": "true",
        "OPENCODE_DISABLE_MODELS_FETCH": "true",
    })
    with (root / "server.log").open("ab") as log:
        process = subprocess.Popen(
            [str(binary), "serve", "--hostname", "127.0.0.1", "--port", str(port)],
            cwd=workspace, env=env, stdout=log, stderr=subprocess.STDOUT,
        )
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def wait_for_health(client, process):
    deadline = time.monotonic() + 20
    while process.poll() is None and time.monotonic() < deadline:
        try:
            return client.get_json("/global/health")
        except (TimeoutError, URLError):
            time.sleep(0.25)
    raise RuntimeError("OpenCode 未就绪，请在临时目录检查 server.log")


def auth_status(client):
    try:
        with client.open("/session", authenticated=False) as response:
            return response.status
    except HTTPError as error:
        with error:
            return error.code


def send_probe(client, session_id, model, timeout, interrupt=False):
    route = f"/session/{session_id}"
    prompt_id = f"msg_{time.time_ns() // 1000000:012x}{uuid.uuid4().hex[:14]}"
    provider, model_id = model.split("/", 1)
    payload = {
        "messageID": prompt_id,
        "model": {"providerID": provider, "modelID": model_id},
        "parts": [{"type": "text", "text": f"Respond with exactly {MARKER}."}],
    }
    events, event_ids = set(), set()
    outcome = {"model": model, "prompt_id": prompt_id, "abort": None}
    deadline = time.monotonic() + timeout
    try:
        with client.open("/event", timeout=min(10, timeout)) as stream:
            client.get_json(f"{route}/prompt_async", payload)
            for event_id, event in event_frames(stream):
                kind = event.get("type")
                properties = event.get("properties", {})
                ids = (properties.get("sessionID"), properties.get("info", {}).get("sessionID"),
                       properties.get("part", {}).get("sessionID"))
                if session_id in ids and kind:
                    events.add(kind)
                    if event_id:
                        event_ids.add(event_id)
                    if kind == "session.status":
                        status = properties.get("status", {})
                        if status.get("type") == "busy" and interrupt:
                            outcome["abort"] = client.get_json(f"{route}/abort", {})
                            break
                        if status.get("type") == "retry":
                            outcome["provider_retry"] = status.get("action", {}).get("reason", "retry")
                            break
                    if kind in {"session.idle", "session.error"}:
                        break
                if time.monotonic() >= deadline:
                    outcome["event_stream"] = "deadline"
                    break
    except (TimeoutError, URLError) as error:
        outcome["event_stream"] = f"HTTP {error.code}" if isinstance(error, HTTPError) else type(error).__name__

    outcome["events"] = sorted(events)
    outcome["event_ids"] = len(event_ids)
    status = client.get_json("/session/status").get(session_id)
    outcome["status"] = status.get("type") if status else None
    outcome["assistant"] = assistant_evidence(client.get_json(f"{route}/message"), prompt_id)
    # 新订阅只取首帧，记录重连握手，补偿能力单独验收。
    try:
        with client.open("/event", timeout=5) as stream:
            first = next(event_frames(stream), None)
            outcome["reconnect_first_event"] = first[1].get("type") if first else None
    except (TimeoutError, URLError) as error:
        outcome["reconnect_error"] = type(error).__name__
    return outcome


def run(binary, model, timeout, ollama_port):
    root = Path(tempfile.mkdtemp(prefix="opencode-poc-")).resolve()
    print(f"临时环境 {root}", flush=True)
    primary, other = root / "repo", root / "other"
    setup_workspace(primary, ollama_port, model)
    setup_workspace(other)
    password = secrets.token_urlsafe(32)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    client = Client(port, primary, password)
    other_client = Client(port, other, password)
    with server(binary, root, primary, port, password) as process:
        health = wait_for_health(client, process)
        session = client.get_json("/session", {"title": "OpenCode PoC"})
        session_id = session["id"]
        other_session = other_client.get_json("/session", {"title": "OpenCode PoC · 第二仓库"})
        primary_ids = {item["id"] for item in client.get_json("/session")}
        other_ids = {item["id"] for item in other_client.get_json("/session")}
        try:
            other_client.get_json(f"/session/{session_id}")
            direct_cross_workspace_status = 200
        except HTTPError as error:
            with error:
                direct_cross_workspace_status = error.code

        evidence = {
            "version": health["version"], "healthy": health["healthy"],
            "without_auth_http_status": auth_status(client),
            "session": session_id,
            "second_session": other_session["id"],
            "session_query_matches": client.get_json(f"/session/{session_id}")["id"] == session_id,
            "workspace_lists_separate": primary_ids == {session_id} and other_ids == {other_session["id"]},
            "direct_cross_workspace_http_status": direct_cross_workspace_status,
        }
        if model:
            evidence["execution"] = send_probe(client, session_id, model, timeout)
            abort_session = client.get_json("/session", {"title": "OpenCode PoC · 取消"})
            evidence["interrupt"] = send_probe(client, abort_session["id"], model, timeout, interrupt=True)

    with server(binary, root, primary, port, password) as process:
        wait_for_health(client, process)
        evidence["session_after_restart"] = client.get_json(f"/session/{session_id}")["id"] == session_id
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--opencode", required=True, type=Path, help="OpenCode 可执行文件")
    parser.add_argument("--model", help="测试模型，格式为 provider/model")
    parser.add_argument("--ollama-port", type=int, help="本地 Ollama 的监听端口")
    parser.add_argument("--timeout", type=int, default=45, help="每次消息验证的超时秒数")
    args = parser.parse_args()
    if args.model and (args.model.count("/") != 1 or not all(args.model.split("/"))):
        parser.error("模型须使用 provider/model 格式")
    if args.timeout < 1:
        parser.error("超时须为正整数")
    if args.ollama_port is not None and (
        not 1 <= args.ollama_port <= 65535 or not (args.model or "").startswith("ollama/")
    ):
        parser.error("本地 Ollama 需要有效端口和 ollama/model 格式")
    evidence = run(args.opencode.resolve(), args.model, args.timeout, args.ollama_port)
    print(json.dumps(evidence, ensure_ascii=False, indent=2))
    checks = ("healthy", "session_query_matches", "workspace_lists_separate", "session_after_restart")
    if any(not evidence[key] for key in checks) or evidence["without_auth_http_status"] != 401:
        return 1
    if args.model:
        reply = evidence["execution"]["assistant"]
        if (not reply or not reply["completed"] or "session.idle" not in evidence["execution"]["events"]
                or evidence["interrupt"]["abort"] is not True):
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
