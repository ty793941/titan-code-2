import importlib.util
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "collaboration/runtime/opencode-adapter/poc.py"
loader = importlib.util.spec_from_file_location("opencode_poc", SCRIPT)
poc = importlib.util.module_from_spec(loader)
loader.loader.exec_module(poc)


class OpenCodePocTests(unittest.TestCase):
    def test_request_uses_loopback_workspace_and_basic_auth(self):
        request = poc.Client(4096, Path("/tmp/poc workspace"), "example").request("/session")
        self.assertEqual(request.full_url, "http://127.0.0.1:4096/session?directory=%2Ftmp%2Fpoc+workspace")
        self.assertEqual(request.get_header("Authorization"), "Basic b3BlbmNvZGU6ZXhhbXBsZQ==")

    def test_event_parser_reads_frames_and_ignores_heartbeats(self):
        lines = [b": heartbeat\n", b"\n", b"id: event-1\n",
                 b'data: {"type":\n', b'data: "session.idle"}\n', b"\n"]
        self.assertEqual(list(poc.event_frames(lines)), [("event-1", {"type": "session.idle"})])

    def test_assistant_evidence_is_bound_to_the_exact_prompt(self):
        messages = [
            {"info": {"role": "assistant", "id": "old", "parentID": "msg_old"},
             "parts": [{"type": "text", "text": "POC_SMOKE_OK"}]},
            {"info": {"role": "assistant", "id": "new", "parentID": "msg_test"},
             "parts": [{"type": "text", "text": "POC_SMOKE_OK"}]},
        ]
        self.assertEqual(poc.assistant_evidence(messages, "msg_test"),
                         {"id": "new", "completed": True, "error": None})
        self.assertIsNone(poc.assistant_evidence(messages, "msg_missing"))


if __name__ == "__main__":
    unittest.main()
