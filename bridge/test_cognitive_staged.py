"""Staged execution tests: حتة حتة execute->review->test->repair.

Run: python3 -m pytest test_cognitive_staged.py -q
 or: python3 test_cognitive_staged.py
"""
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from peacock_cognitive import CognitiveRuntime  # noqa: E402


def make_runtime(model_replies=None, tool_fn=None):
    replies = list(model_replies or [])
    calls = {"model": [], "tools": []}

    def call_gemma(messages, max_tokens, label):
        calls["model"].append(label)
        content = replies.pop(0) if replies else "ok"
        return {"content": content, "finish_reason": "stop",
                "usage": {"prompt_tokens": 10, "completion_tokens": 5},
                "latency_s": 0.01, "waited_s": 0}

    def run_tool(tool, args, approved=False, explicit_approved=False,
                 source="cognitive"):
        calls["tools"].append((tool, dict(args or {})))
        if tool_fn:
            return tool_fn(tool, args or {})
        return "exit_code=0\nok"

    def permission_check(tool, args, approved=False,
                         explicit_approved=False, source="cognitive"):
        return {"level": "A", "decision": "allow", "allowed": True,
                "requires_approval": False, "requires_explicit": False,
                "reason": ""}

    tmp = tempfile.mkdtemp(prefix="cog-staged-")
    rt = CognitiveRuntime(
        callbacks={"call_gemma": call_gemma, "run_tool": run_tool,
                   "permission_check": permission_check},
        state_dir=tmp)
    return rt, calls


def test_repair_fixes_file_then_next_stage_runs():
    files = {}

    def tool_fn(tool, args):
        if tool == "write_file":
            files[args["path"]] = args["content"]
            return f"written: {args['path']}"
        if tool == "laptop_shell":
            good = "return a + b" in files.get("calc.py", "")
            return ("exit_code=0\nPASS" if good
                    else "exit_code=1\nAssertionError: add(2,3)!=5")
        return "ok"

    rt, calls = make_runtime(
        model_replies=["```python\ndef add(a, b):\n    return a + b\n```"],
        tool_fn=tool_fn)
    task = rt.run({
        "goal": "ابني آلة حاسبة صغيرة على مراحل واختبر كل مرحلة",
        "budget": "DEEP", "staged": True, "stage_attempts": 3,
        "plan": [
            {"id": "w1", "title": "اكتب calc.py", "tool": "write_file",
             "stage": 1, "role": "execute", "retries": 0,
             "args": {"path": "calc.py",
                      "content": "def add(a, b):\n    return a - b\n"}},
            {"id": "t1", "title": "اختبر add", "tool": "laptop_shell",
             "stage": 1, "role": "test", "retries": 0,
             "args": {"command": "python -c assert add"},
             "verify": {"exit_code": 0}},
            {"id": "w2", "title": "اكتب README", "tool": "write_file",
             "stage": 2, "role": "execute", "retries": 0,
             "args": {"path": "README.md", "content": "calc"}},
            {"id": "t2", "title": "اختبر README", "tool": "laptop_shell",
             "stage": 2, "role": "test", "retries": 0,
             "args": {"command": "check readme"},
             "verify": {"exit_code": 0}},
        ]})
    assert task["status"] == "completed", task["summary"]
    assert "return a + b" in files["calc.py"]
    assert files["README.md"] == "calc"
    stages = {r["stage"]: r for r in task["stages"]}
    assert stages[1]["status"] == "passed" and stages[1]["attempts"] == 2
    assert stages[2]["status"] == "passed" and stages[2]["attempts"] == 1
    # stage 2 write happened only after stage 1 test passed (2nd shell call)
    order = [t for t, _ in calls["tools"]]
    assert order == ["write_file", "laptop_shell", "write_file",
                     "laptop_shell", "write_file", "laptop_shell"], order


def test_stage_failure_blocks_later_stages_and_resumes():
    state = {"fixed": False}

    def tool_fn(tool, args):
        if tool == "laptop_shell" and "stage1" in args.get("command", ""):
            return "exit_code=0" if state["fixed"] else "exit_code=1\nfail"
        return "exit_code=0"

    rt, calls = make_runtime(model_replies=["try fix"] * 5, tool_fn=tool_fn)
    task = rt.run({
        "goal": "مهمة مرحلتين", "budget": "EXTENDED", "staged": True,
        "stage_attempts": 2,
        "plan": [
            {"id": "a", "title": "مرحلة 1", "tool": None, "stage": 1,
             "role": "execute", "retries": 0,
             "args": {"prompt": "do stage 1"}},
            {"id": "ta", "title": "اختبار 1", "tool": "laptop_shell",
             "stage": 1, "role": "test", "retries": 0,
             "args": {"command": "stage1 test"},
             "verify": {"exit_code": 0}},
            {"id": "b", "title": "مرحلة 2", "tool": None, "stage": 2,
             "role": "execute", "retries": 0,
             "args": {"prompt": "do stage 2"}},
        ]})
    assert task["status"] == "resumable", task["status"]
    steps = {s["id"]: s for s in task["plan"]}
    assert steps["b"]["status"] == "pending"  # never started
    stages = {r["stage"]: r for r in task["stages"]}
    assert stages[1]["status"] == "failed" and stages[1]["attempts"] == 2
    # resume after the underlying problem is fixed: fresh attempts, passes
    state["fixed"] = True
    task2 = rt.resume(task["id"], {})
    assert task2["status"] == "completed", task2["summary"]
    steps2 = {s["id"]: s for s in task2["plan"]}
    assert steps2["b"]["status"] == "completed"


def test_model_step_verify_repair_retry():
    rt, calls = make_runtime(model_replies=[
        "wrong answer",            # stage 1 execute (verify fails)
        "use the word CORRECT",    # repair guidance
        "the CORRECT answer",      # retry passes
    ])
    task = rt.run({
        "goal": "جاوب على مراحل", "budget": "DEEP", "staged": True,
        "stage_attempts": 3,
        "plan": [
            {"id": "m1", "title": "جاوب", "tool": None, "stage": 1,
             "role": "execute", "retries": 0,
             "args": {"prompt": "answer"},
             "verify": {"contains": "CORRECT"}},
        ]})
    assert task["status"] == "completed", task["summary"]
    assert task["stages"][0]["attempts"] == 2


def test_auto_staged_for_extended_and_stage_fields():
    rt, calls = make_runtime(model_replies=["one", "two"])
    task = rt.run({
        "goal": "مشروع كامل من الصفر", "budget": "EXTENDED",
        "plan": [
            {"id": "s1", "title": "حتة 1", "tool": None, "retries": 0,
             "args": {"prompt": "a"}},
            {"id": "s2", "title": "حتة 2", "tool": None, "retries": 0,
             "args": {"prompt": "b"}},
        ]})
    assert task["staged"] is True
    assert task["status"] == "completed"
    assert len(task["stages"]) == 2  # each execute step its own stage


def test_approval_park_mid_repair_does_not_burn_attempt():
    files = {}
    gate = {"fix_approved": False}

    def tool_fn(tool, args):
        if tool == "write_file":
            files[args["path"]] = args["content"]
            return "written"
        if tool == "laptop_shell":
            good = "return a + b" in files.get("calc.py", "")
            return "exit_code=0\nPASS" if good else "exit_code=1\nfail"
        return "ok"

    rt, calls = make_runtime(
        model_replies=["```python\ndef add(a, b):\n    return a + b\n```"],
        tool_fn=tool_fn)
    orig_perm = rt.callbacks["permission_check"]

    def permission_check(tool, args, approved=False,
                         explicit_approved=False, source="cognitive"):
        if tool == "write_file" and "return a + b" in (args or {}).get(
                "content", "") and not approved:
            return {"level": "C", "decision": "approval_required",
                    "allowed": False, "requires_approval": True,
                    "requires_explicit": False, "reason": "needs approval"}
        return orig_perm(tool, args, approved, explicit_approved, source)

    rt.callbacks["permission_check"] = permission_check
    task = rt.run({
        "goal": "مرحلة بموافقة", "budget": "DEEP", "staged": True,
        "stage_attempts": 2,
        "plan": [
            {"id": "w1", "title": "w", "tool": "write_file", "stage": 1,
             "role": "execute", "retries": 0,
             "args": {"path": "calc.py",
                      "content": "def add(a, b):\n    return a - b\n"}},
            {"id": "t1", "title": "t", "tool": "laptop_shell", "stage": 1,
             "role": "test", "retries": 0, "args": {"command": "test"},
             "verify": {"exit_code": 0, "contains": "PASS"}},
        ]})
    assert task["status"] == "awaiting_approval", task["status"]
    assert task["pending_approval"]["step_id"] == "w1-fix1"
    task2 = rt.approve(task["id"], "w1-fix1", True)
    assert task2["status"] == "completed", task2["summary"]
    assert task2["stages"][0]["attempts"] == 1  # park did not burn an attempt
    assert "return a + b" in files["calc.py"]


if __name__ == "__main__":
    test_repair_fixes_file_then_next_stage_runs()
    test_stage_failure_blocks_later_stages_and_resumes()
    test_model_step_verify_repair_retry()
    test_auto_staged_for_extended_and_stage_fields()
    test_approval_park_mid_repair_does_not_burn_attempt()
    print("ALL PASS (5 staged tests)")
