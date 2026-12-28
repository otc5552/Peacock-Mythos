"""Approval cards survive a restart, and each one works once."""
import os, tempfile
from pathlib import Path

os.environ["PEACOCK_PENDING_FILE"] = str(Path(tempfile.mkdtemp()) / "pending.json")
import peacock_bridge as b

gate = {"level": "C", "reason": "r", "requires_explicit": False, "level_meaning": "x"}
b._approval_response([], [], "laptop_shell", {"command": "Get-Date"}, "", gate)
(aid,) = b._AGENT_PENDING
b._AGENT_PENDING.clear()
b._pending_load()  # what a restart does
assert aid in b._AGENT_PENDING
assert b.agent_approve({"id": aid, "approved": False})[1]["status"] == "rejected"
b._AGENT_PENDING.clear()
b._pending_load()
assert aid not in b._AGENT_PENDING, "a used card must not come back"
print("PASS")
