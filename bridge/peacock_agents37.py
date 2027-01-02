"""Peacock specialist agents (37 + Messenger) + coordinator (sibling of peacock_bridge).

One local model manages 37 specialists.  Deterministic tool work may run
in parallel (bounded); anything that needs the model is serialised on a
single lock because there is exactly one model slot.  Mutating tasks in
the same project (or touching the same write path) never run together.
Every agent has a hard A-D ceiling and a tool allowlist; the bridge's own
permission gate still decides approval for every single tool call, so a
C/D action parks as ``blocked_approval`` instead of running.

The bridge hands in callbacks (tool runner, permission classify/check,
model caller, audit, stop flag, state dir); this module never imports
the bridge and never touches model weights/settings.
"""

import ast
import csv
import difflib
import hashlib
import io
import json
import re
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from html.parser import HTMLParser
from pathlib import Path

VERSION = "1.2.0"
LEVEL_ORDER = {"A": 0, "B": 1, "C": 2, "D": 3}

# id, name_ar, ceiling, tools, description, handler kind
_ROWS = [
    ("gmail", "مسؤول جيميل", "C",
     ["integration_read", "integration_draft", "integration_send", "integrations_status"],
     "قراءة وبحث ومسودات جيميل؛ الإرسال بموافقة C.", "gmail"),
    ("github", "مسؤول جيت هب", "C",
     ["integration_read", "integration_draft", "integration_send", "integrations_status"],
     "مستودعات وIssues وPRs؛ الكتابة على مستودعاته، وغيرها بموافقة.", "github"),
    ("internet", "مسؤول الإنترنت الكامل", "B",
     ["web_search", "deep_search", "fetch_url", "browser_open"],
     "بحث وتصفح وقراءة مواقع مع حارس حقن التعليمات.", "internet"),
    ("file_inspector", "مسؤول فحص الملفات", "A",
     ["list_dir", "read_file", "read_document"],
     "جرد وفحص ملفات ومجلدات؛ قراءة بس، والأسرار مرفوضة.", "files"),
    ("reviewer", "مسؤول المراجعة", "A",
     ["read_file", "ecosystem_status", "events_list"],
     "مراجعة كود/نتيجة مقابل الهدف والأدلة؛ قراءة بس.", "review"),
    ("debugger", "مسؤول التصحيح", "C",
     ["read_file", "laptop_shell", "write_file"],
     "تشخيص أخطاء من traceback وأدلة، وإصلاح بموافقة عند الكتابة.", "debug"),
    ("app_builder", "مسؤول بناء التطبيقات", "C",
     ["write_file", "read_file", "list_dir", "laptop_shell", "project_create", "project_next"],
     "بناء تطبيقات مرحليًا: هيكل ثم كود ثم اختبار.", "appbuild"),
    ("tester", "مسؤول الاختبارات", "B",
     ["laptop_shell", "read_file"],
     "تشغيل اختبارات حقيقية والحكم بالأدلة بس.", "test"),
    ("drive", "مسؤول درايف", "C",
     ["integration_read", "integration_draft", "integration_send", "integrations_status"],
     "ملفات Google Drive قراءة ورفعًا بموافقة.", "drive"),
    ("calendar", "مسؤول التقويم", "C",
     ["integration_read", "integration_draft", "integration_send", "schedule_list", "integrations_status"],
     "مواعيد Google Calendar؛ الإنشاء بموافقة.", "calendar"),
    ("word", "مسؤول وورد", "C",
     ["create_document", "read_document", "edit_document"],
     "إنشاء وقراءة وتعديل مستندات Word.", "doc:docx"),
    ("excel", "مسؤول إكسل", "C",
     ["create_document", "read_document", "edit_document"],
     "إنشاء وقراءة وتعديل جداول Excel.", "doc:xlsx"),
    ("powerpoint", "مسؤول باوربوينت", "C",
     ["create_document", "read_document", "edit_document"],
     "إنشاء وقراءة وتعديل عروض PowerPoint.", "doc:pptx"),
    ("pdf", "مسؤول PDF", "C",
     ["create_document", "read_document"],
     "إنشاء وقراءة ملفات PDF.", "doc:pdf"),
    ("android", "مسؤول أندرويد", "C",
     ["android_reverse", "laptop_shell", "read_file", "write_file", "list_dir"],
     "فحص APK وبناء/تعديل تطبيقات أندرويد وGradle.", "android"),
    ("desktop", "مسؤول ديسكتوب", "C",
     ["write_file", "read_file", "laptop_shell", "list_dir"],
     "برامج سطح مكتب: هيكل وتشغيل واختبار.", "desktop"),
    ("frontend", "مسؤول الفرونت إند", "C",
     ["write_file", "read_file", "fetch_url"],
     "واجهات ويب HTML/CSS/JS مع فحص بنية وRTL.", "frontend"),
    ("backend", "مسؤول الباك إند", "C",
     ["write_file", "read_file", "laptop_shell"],
     "APIs وخدمات خلفية مع فحص مسارات ومصادقة.", "backend"),
    ("database", "مسؤول قواعد البيانات", "B",
     ["read_file", "laptop_shell"],
     "فحص مخططات SQL/SQLite واستعلامات آمنة.", "database"),
    ("devops", "مسؤول نشر السيرفر", "C",
     ["read_file", "write_file", "laptop_shell", "fetch_url"],
     "Docker ونشر وفحص صحة خدمات؛ النشر الفعلي بموافقة.", "devops"),
    ("security", "مسؤول الأمان", "A",
     ["read_file", "list_dir"],
     "فحص دفاعي OWASP/CWE وأسرار مكشوفة؛ قراءة بس.", "security"),
    ("memory", "مسؤول الذاكرة", "B",
     ["memory_recall", "memory_save"],
     "حفظ واسترجاع ذاكرة طويلة؛ الأسرار مرفوضة، والحذف مش صلاحيته.", "memory"),
    ("scheduler", "مسؤول الجدولة", "B",
     ["schedule_list", "scheduler_create", "notify"],
     "مهام مجدولة وتذكيرات وإشعارات.", "scheduler"),
    ("facebook", "مسؤول فيسبوك والصفحات", "C",
     ["browser_open", "fetch_url", "integration_draft", "accounts_status"],
     "صفحات فيسبوك: مسودات منشورات وردود؛ النشر بموافقة.", "facebook"),
    ("messenger", "مسؤول ماسينجر", "C",
     ["integration_draft", "integration_send", "integrations_status", "accounts_status"],
     "ماسينجر صفحة شركة بيكوك ايه اي: حالة الربط ومسودات ردود؛ الرد على عميل بموافقة C، ومستقل عن فيسبوك وواتساب.", "messenger"),
    ("messaging", "مسؤول واتساب وتيليجرام", "C",
     ["integration_draft", "integration_send", "integrations_status"],
     "مسودات وإرسال رسمي واتساب/تيليجرام؛ الإرسال بموافقة C.", "messaging"),
    ("translator", "مسؤول الترجمة", "B",
     ["memory_recall"],
     "ترجمة عربي/إنجليزي بالمصطلحات المحفوظة والنموذج عند الحاجة.", "translate"),
    ("marketing", "مسؤول التسويق", "B",
     ["web_search", "create_document", "integration_draft"],
     "محتوى تسويقي ومنشورات شركة بيكوك ايه اي بلا أسعار مخترعة.", "marketing"),
    ("jobs", "مسؤول الوظائف", "B",
     ["web_search", "deep_search", "create_document"],
     "بحث وظائف AI وتجهيز CV وخطابات بصدق (إنجليزي متوسط).", "jobs"),
    ("finance", "مسؤول المالية", "B",
     ["create_document", "read_document"],
     "حسابات وميزانيات ومتابعة مدفوع/باقي؛ بلا دفع فعلي.", "finance"),
    ("customer_support", "مسؤول دعم العملاء", "B",
     ["integration_draft", "memory_recall"],
     "ردود عملاء وطلبات بوتات؛ بلا أسعار ثابتة مخترعة.", "support"),
    ("researcher", "مسؤول البحث العميق", "A",
     ["deep_search", "web_search", "fetch_url", "memory_recall"],
     "بحث عميق بمصادر واسترجاع ذاكرة؛ قراءة بس.", "research"),
    ("planner", "مسؤول التخطيط", "B",
     ["memory_recall", "ecosystem_status", "bg_task_create", "project_plan"],
     "تقسيم الهدف لمراحل واعتماديات قابلة للاختبار.", "plan"),
    ("architect", "مسؤول المعمارية", "B",
     ["list_dir", "read_file", "ecosystem_status"],
     "تحليل بنية مشروع وحدود مكونات ومخاطر.", "architect"),
    ("data_analyst", "مسؤول تحليل البيانات", "B",
     ["read_file", "create_document"],
     "إحصاء CSV/جداول واستنتاجات بالأرقام.", "data"),
    ("rag_curator", "مسؤول معرفة RAG", "B",
     ["memory_recall", "ecosystem_status", "read_file"],
     "فحص واسترجاع معرفة RAG واقتراح إثرائها.", "rag"),
    ("summarizer", "مسؤول التلخيص", "B",
     ["proactive_digest", "events_list", "memory_save"],
     "ملخصات وتقارير حالة من الأدلة.", "summary"),
    ("executor", "المنفذ العام", "C",
     ["laptop_shell", "write_file", "read_file", "create_document", "integration_send"],
     "تنفيذ عام على اللاب؛ C بموافقة وD ممنوع عليه.", "exec"),
]

AGENTS = {
    row[0]: {
        "id": row[0],
        "name_ar": row[1],
        "max_level": row[2],
        "tools": list(row[3]),
        "description": row[4],
        "handler": row[5],
        "role_prompt": (
            f"أنت {row[1]} في فريق بيكوك (38 وكيلًا) بإدارة بيكوك ميثوس 4.5. "
            f"مجالك: {row[4]} اشتغل بالأدلة بس، ومتخترعش نتائج، "
            f"وسقف صلاحيتك {row[2]}."
        ),
    }
    for row in _ROWS
}
assert len(AGENTS) == 38, len(AGENTS)

# Backward-compatible aliases for the old 8-specialist surface (not counted).
ALIASES = {"browser": "internet", "integrator": "executor"}

# The model does not always emit the exact id: Arabic role names, dashes,
# spaces and near-synonyms must land on the right specialist instead of
# failing the whole delegation.
_SYNONYMS = {
    "files": "file_inspector", "file": "file_inspector",
    "inspector": "file_inspector", "review": "reviewer",
    "debug": "debugger", "appbuilder": "app_builder",
    "builder": "app_builder", "test": "tester", "tests": "tester",
    "research": "researcher", "plan": "planner", "summary": "summarizer",
    "summarize": "summarizer", "data": "data_analyst",
    "rag": "rag_curator", "support": "customer_support",
    "translate": "translator", "translation": "translator",
    "message": "messaging", "messages": "messaging",
    "whatsapp": "messaging", "telegram": "messaging",
    "fb": "facebook", "facebookpage": "facebook", "msg": "messenger",
    "web": "internet", "search": "researcher", "exec": "executor",
    "general": "executor", "deploy": "devops", "server": "devops",
    "db": "database", "sql": "database", "pptx": "powerpoint",
    "docx": "word", "xlsx": "excel", "mail": "gmail", "email": "gmail",
    "repo": "github", "repos": "github", "front": "frontend",
    "back": "backend", "arch": "architect", "architecture": "architect",
    # Tool names the model mistakes for agents (measured live 27 Dec:
    # it emitted agent="create_document" instead of "word").
    "createdocument": "word", "document": "word", "doc": "word",
    "websearch": "internet", "deepsearch": "researcher",
    "fetchurl": "internet", "browseropen": "internet",
    "listdir": "file_inspector", "readfile": "file_inspector",
    "readdocument": "word", "editdocument": "word",
    "laptopshell": "executor", "writefile": "executor",
    "memorysave": "memory", "memoryrecall": "memory",
    "schedulercreate": "scheduler", "integrationread": "executor",
    "androidreverse": "android",
}
_AR_NAME_TO_ID = {a["name_ar"]: aid for aid, a in AGENTS.items()}
_AR_NAME_TO_ID.update({
    a["name_ar"].replace("مسؤول ", ""): aid for aid, a in AGENTS.items()})


def normalize_agent_id(raw):
    """Best-effort id for whatever the model emitted; '' if unknown."""
    t = str(raw or "").strip()
    if t in AGENTS:
        return t
    if t in _AR_NAME_TO_ID:
        return _AR_NAME_TO_ID[t]
    key = re.sub(r"[\s\-]+", "_", t.lower())
    if key in AGENTS:
        return key
    if key in ALIASES:
        return ALIASES[key]
    squashed = key.replace("_", "")
    if squashed in _SYNONYMS:
        return _SYNONYMS[squashed]
    if key in _SYNONYMS:
        return _SYNONYMS[key]
    return ""


def compact_task(task):
    """Model-facing result: status + evidence only, no bookkeeping bulk,
    so the result fits the context and the model can build on it."""
    if not isinstance(task, dict):
        return {"status": "unknown"}
    out = {"id": task.get("id"), "agent": task.get("agent"),
           "status": task.get("status")}
    if task.get("error"):
        out["error"] = str(task["error"])[:500]
    if task.get("result") is not None:
        out["result"] = task["result"]
    return out


def specialists_dict():
    """Registry in the bridge's old SPECIALISTS shape (+ aliases)."""
    out = {
        aid: {
            "name_ar": a["name_ar"],
            "max_level": a["max_level"],
            "tools": list(a["tools"]),
            "description": a["description"],
        }
        for aid, a in AGENTS.items()
    }
    for alias, target in ALIASES.items():
        out[alias] = dict(out[target])
    return out


# ---------------------------------------------------------------- handlers
class Ctx:
    def __init__(self, coord, agent, task, deps=None):
        self.coord = coord
        self.agent = agent
        self.task = task
        # Evidence from finished dependencies: a dependent agent works on
        # what the previous agents actually found, not on a blank input.
        self.deps = deps or []

    def dep_text(self, limit=4000):
        parts = []
        for d in self.deps:
            res = d.get("result")
            if isinstance(res, dict):
                # Prefer the human-readable evidence field over raw JSON.
                for key in ("summary", "model_reply", "search",
                            "deep_search", "read", "listing", "recall"):
                    if res.get(key):
                        res = res[key]
                        break
            parts.append("[%s] %s" % (
                d.get("agent"),
                (res if isinstance(res, str) else json.dumps(
                    res, ensure_ascii=False, default=str))[:limit]))
        return "\n".join(parts)

    def tool(self, name, args=None):
        return self.coord.call_tool(self.agent, self.task, name, args or {})


def _txt(task):
    return str(task.get("input") or task.get("title") or "")


def _args(task):
    a = task.get("args")
    return a if isinstance(a, dict) else {}


def _integration(ctx, iid, read_action, read_args=None):
    status = ctx.tool("integrations_status", {})
    out = {"integration": iid, "status_tool": str(status)[:1200]}
    if read_action:
        try:
            out["read"] = str(
                ctx.tool(
                    "integration_read",
                    {"integration": iid, "action": read_action,
                     "args": read_args or {}},
                )
            )[:4000]
        except RuntimeError as e:
            if "setup_required" in str(e):
                # Agent works; the service itself is not connected yet.
                # Report that honestly instead of failing the task.
                out["status"] = "setup_required"
                out["detail"] = str(e)[:800]
                out["next"] = "اربط Google من /integrations/google/start على اللاب"
            else:
                raise
    return out


def _ast_info(code):
    tree = ast.parse(code)
    funcs = [n.name for n in ast.walk(tree) if isinstance(n, ast.FunctionDef)]
    classes = [n.name for n in ast.walk(tree) if isinstance(n, ast.ClassDef)]
    imports = sorted(
        {
            (n.module or "").split(".")[0]
            for n in ast.walk(tree)
            if isinstance(n, ast.ImportFrom)
        }
        | {a.name.split(".")[0] for n in ast.walk(tree) if isinstance(n, ast.Import) for a in n.names}
    )
    branches = sum(
        isinstance(n, (ast.If, ast.For, ast.While, ast.Try, ast.BoolOp))
        for n in ast.walk(tree)
    )
    return {"functions": funcs, "classes": classes, "imports": imports,
            "branch_points": branches, "lines": code.count("\n") + 1}


_SECRET_PATTERNS = [
    ("CWE-798 hardcoded credential", r"(?i)(password|secret|api[_-]?key|token)\s*[:=]\s*['\"][^'\"]{6,}"),
    ("CWE-78 shell injection risk", r"(os\.system|shell\s*=\s*True|subprocess\.[a-z]+\([^)]*\+)"),
    ("CWE-89 SQL injection risk", r"(?i)(execute|executemany)\s*\([^)]*(%|\+|f['\"])"),
    ("CWE-95 eval/exec", r"\b(eval|exec)\s*\("),
    ("CWE-327 weak hash", r"hashlib\.(md5|sha1)\s*\("),
    ("CWE-295 TLS verify off", r"verify\s*=\s*False"),
]


def _security_scan(code):
    findings = []
    for label, pat in _SECRET_PATTERNS:
        for m in re.finditer(pat, code):
            line = code[: m.start()].count("\n") + 1
            findings.append({"rule": label, "line": line})  # never the value
    return {"findings": findings, "count": len(findings),
            "note": "فحص دفاعي؛ القيم نفسها ما بتتعرضش"}


_GLOSSARY = {
    "bot": "بوت", "application": "تطبيق", "server": "سيرفر", "database": "قاعدة بيانات",
    "website": "موقع", "customer": "عميل", "price": "سعر", "order": "طلب",
    "بوت": "bot", "تطبيق": "application", "سيرفر": "server", "عميل": "customer",
    "سعر": "price", "طلب": "order", "موقع": "website", "قاعدة بيانات": "database",
}


def _handler(kind, ctx):
    task, text, args = ctx.task, _txt(ctx.task), _args(ctx.task)
    if ctx.deps and not str(task.get("input") or "").strip():
        # Dependent step with no own input works on prior evidence;
        # the auto title (agent id) must not shadow it.
        text = ctx.dep_text()
    if kind == "gmail":
        if args.get("draft"):
            return {"draft": str(ctx.tool("integration_draft", {
                "integration": "gmail", "action": "draft_email",
                "args": args["draft"]}))[:2000]}
        return _integration(ctx, "gmail", "list_messages",
                            {"query": args.get("query", ""), "limit": int(args.get("limit", 5))})
    if kind == "github":
        if args.get("repo"):
            return _integration(ctx, "github", "repo", args["repo"])
        return _integration(ctx, "github", "my_repos", {})
    if kind == "drive":
        return _integration(ctx, "drive", "list_files", {"limit": int(args.get("limit", 10))})
    if kind == "calendar":
        out = _integration(ctx, "calendar", "list_events", {"limit": int(args.get("limit", 10))})
        out["schedule"] = str(ctx.tool("schedule_list", {}))[:1500]
        return out
    if kind == "internet":
        if args.get("url"):
            return {"url": args["url"],
                    "page": str(ctx.tool("fetch_url", {"url": args["url"]}))[:4000]}
        return {"search": str(ctx.tool("web_search", {"query": text}))[:4000]}
    if kind == "research":
        return {"deep_search": str(ctx.tool("deep_search", {"query": text}))[:5000]}
    if kind == "files":
        # The model often puts the path in input, not args (measured
        # live: it delegated file_inspector with the path in the
        # sentence and the handler silently listed ".").
        path = args.get("path")
        if not path:
            m = re.search(r"[A-Za-z]:\\[^\s\"']*", text)
            path = m.group(0).rstrip(".,،") if m else "."
        listing = str(ctx.tool("list_dir", {"path": path}))
        cats = {}
        for name in re.findall(r"[\w.\- ]+\.[A-Za-z0-9]{1,8}", listing):
            ext = name.rsplit(".", 1)[-1].lower()
            cats[ext] = cats.get(ext, 0) + 1
        return {"path": path, "listing": listing[:3000], "by_extension": cats}
    if kind == "review":
        code = args.get("code") or text
        info = _ast_info(code)
        issues = []
        if info["branch_points"] > 20:
            issues.append("تعقيد عالي: قسّم الدوال")
        if not info["functions"]:
            issues.append("مفيش دوال: كود إجرائي صعب اختباره")
        return {"ast": info, "issues": issues, "verdict": "يحتاج تعديل" if issues else "سليم بنيويًا"}
    if kind == "debug":
        tb = args.get("traceback") or text
        m = re.search(r"(\w+(?:Error|Exception|Warning))(?::\s*(.*))?$", tb.strip(), re.M)
        frames = re.findall(r'File "([^"]+)", line (\d+)', tb)
        return {"error_type": m.group(1) if m else "غير معروف",
                "message": (m.group(2) or "")[:300] if m else "",
                "frames": [{"file": f, "line": int(n)} for f, n in frames[-5:]],
                "next": "افحص آخر إطار ومدخلاته، واعمل اختبار يعيد إنتاج الخطأ قبل الإصلاح"}
    if kind == "appbuild":
        name = re.sub(r"[^\w\-]+", "-", str(args.get("name") or "peacock-app"))[:40]
        plan = ["هيكل المشروع", "النواة والمنطق", "الواجهة/API", "اختبارات", "مراجعة ونشر"]
        return {"app": name, "stages": plan,
                "note": "البناء الفعلي مرحليًا عبر الرن تايم؛ كل مرحلة باختبار قبل التالية"}
    if kind == "test":
        cmd = args.get("command") or "echo peacock-test-ok"
        return {"command": cmd, "output": str(ctx.tool("laptop_shell", {"command": cmd}))[:3000]}
    if kind.startswith("doc:"):
        fmt = kind.split(":", 1)[1]
        if args.get("read"):
            return {"read": str(ctx.tool("read_document", args["read"]))[:4000]}
        stamp = int(time.time())
        fname = args.get("filename") or f"agents37-{fmt}-{stamp}.{fmt}"
        body = args.get("body") or text or "مستند من فريق بيكوك"
        if ctx.deps:
            # A document step after research/summary must contain the
            # evidence, not only the model's placeholder sentence.
            evidence = ctx.dep_text(3000)
            if evidence and evidence[:80] not in body:
                body = body + "\n\n" + evidence
        return {"created": str(ctx.tool("create_document", {
            "filename": fname, "format": fmt, "title": args.get("title") or "بيكوك",
            "content": body}))[:2000]}
    if kind == "android":
        manifest = args.get("manifest") or text
        perms = re.findall(r'android\.permission\.([A-Z_]+)', manifest)
        pkg = re.search(r'package\s*=\s*"([^"]+)"', manifest)
        return {"package": pkg.group(1) if pkg else None, "permissions": sorted(set(perms)),
                "note": "فحص APK الكامل بأداة android_reverse عند إرسال ملف"}
    if kind == "desktop":
        return {"plan": ["نقطة دخول", "واجهة", "منطق", "تغليف exe", "اختبار تشغيل"],
                "stack_hint": "Python/PySide أو Electron حسب الحاجة"}
    if kind == "frontend":
        html = args.get("html") or text

        class P(HTMLParser):
            def __init__(self):
                super().__init__()
                self.tags = []

            def handle_starttag(self, tag, attrs):
                self.tags.append(tag)

        p = P()
        p.feed(html)
        return {"tags": {t: p.tags.count(t) for t in sorted(set(p.tags))},
                "rtl": 'dir="rtl"' in html or "dir='rtl'" in html,
                "has_title": "title" in p.tags}
    if kind == "backend":
        code = args.get("code") or text
        routes = re.findall(r"@\w+\.(get|post|put|delete|patch)\(\s*['\"]([^'\"]+)", code)
        return {"routes": [{"method": m.upper(), "path": p} for m, p in routes],
                "ast": _ast_info(code) if code.strip() else None}
    if kind == "database":
        sql = args.get("sql") or text
        tables = re.findall(r"(?i)create\s+table\s+(?:if\s+not\s+exists\s+)?[\"'`]?(\w+)", sql)
        risky = [w for w in ("drop table", "truncate", "delete from") if w in sql.lower()]
        return {"tables": tables, "risky_statements": risky,
                "note": "أي حذف/تعديل بيانات مستوى D بموافقة صريحة"}
    if kind == "devops":
        docker = args.get("dockerfile") or text
        return {"has_from": bool(re.search(r"(?im)^from\s+\S+", docker)),
                "has_cmd": bool(re.search(r"(?im)^(cmd|entrypoint)\s", docker)),
                "exposed": re.findall(r"(?im)^expose\s+(\d+)", docker),
                "note": "النشر الفعلي على سيرفر بموافقة C"}
    if kind == "security":
        return _security_scan(args.get("code") or text)
    if kind == "memory":
        if args.get("save"):
            return {"saved": str(ctx.tool("memory_save", {"text": args["save"]}))[:1000]}
        return {"recall": str(ctx.tool("memory_recall", {"query": text}))[:3000]}
    if kind == "scheduler":
        return {"schedule": str(ctx.tool("schedule_list", {}))[:3000]}
    if kind == "facebook":
        draft = (f"من شركة بيكوك ايه اي: {text}\n"
                 "للتواصل واتساب: 01226660053") if text else ""
        return {"post_draft": draft, "note": "مسودة بس؛ النشر بموافقة صاحب الصفحة"}
    if kind == "messenger":
        # Independent Messenger specialist: local reply draft + honest
        # link state.  Sending a customer reply is C-gated and never
        # happens from this deterministic handler.
        draft = ("أهلًا بيك في شركة بيكوك ايه اي. "
                 f"بخصوص رسالتك: {text} — ابعتلنا تفاصيل الفكرة "
                 "وهنرد عليك بالخطوات. السعر بيتحدد حسب المطلوب، "
                 "مفيش سعر ثابت. للتواصل واتساب: 01226660053") if text else ""
        return {"reply_draft": draft,
                "channel": "messenger",
                "note": "مسودة محلية بس، ما اتبعتش حاجة؛ الرد على عميل "
                        "بموافقة C، والوصول للجمهور العام محتاج مراجعة "
                        "Meta لصلاحية pages_messaging"}
    if kind == "messaging":
        return {"draft": str(ctx.tool("integration_draft", {
            "integration": "messaging", "action": "draft_message",
            "args": {"body": text}}))[:2000],
            "note": "مسودة محلية؛ الإرسال بموافقة C وربط رسمي"}
    if kind == "translate":
        words = re.findall(r"[A-Za-z]+|[\u0621-\u064a]+", text)
        mapped = [_GLOSSARY.get(w.lower(), _GLOSSARY.get(w, w)) for w in words]
        return {"source": text, "glossary_translation": " ".join(mapped),
                "note": "مصطلحات حتمية؛ النصوص الطويلة تترجم بالنموذج (use_model)"}
    if kind == "marketing":
        return {"post_draft": f"شركة بيكوك ايه اي — {text}\nبوتات واتساب وتيليجرام وتطبيقات ومواقع. واتساب: 01226660053",
                "rule": "بلا أسعار أو نتائج مخترعة"}
    if kind == "jobs":
        return {"search": str(ctx.tool("web_search", {"query": text or "remote AI engineer jobs EMEA"}))[:4000],
                "rule": "إنجليزي متوسط يُذكر بصدق؛ لا تقديم بلا موافقة"}
    if kind == "finance":
        nums = [float(x) for x in re.findall(r"-?\d+(?:\.\d+)?", text)]
        return {"numbers": nums, "total": sum(nums),
                "note": "حساب بس؛ أي دفع فعلي مستوى D بموافقة صريحة"}
    if kind == "support":
        return {"reply_draft": ("أهلًا بيك في شركة بيكوك ايه اي. "
                                 f"بخصوص: {text} — ابعتلنا تفاصيل الفكرة وهنرد عليك بالخطوات. "
                                 "السعر بيتحدد حسب المطلوب، مفيش سعر ثابت."),
                "note": "مسودة رد؛ الإرسال للعميل بموافقة"}
    if kind == "plan":
        goal = text or "هدف"
        stages = [
            {"stage": 1, "title": "فحص وجمع أدلة", "agent": "file_inspector", "depends_on": []},
            {"stage": 2, "title": "تنفيذ أصغر نسخة شغالة", "agent": "app_builder", "depends_on": [1]},
            {"stage": 3, "title": "اختبار فعلي", "agent": "tester", "depends_on": [2]},
            {"stage": 4, "title": "مراجعة وإصلاح", "agent": "reviewer", "depends_on": [3]},
        ]
        return {"goal": goal, "stages": stages}
    if kind == "architect":
        return {"ecosystem": str(ctx.tool("ecosystem_status", {}))[:3000]}
    if kind == "data":
        raw = args.get("csv") or text
        rows = list(csv.DictReader(io.StringIO(raw)))
        stats = {}
        for col in (rows[0].keys() if rows else []):
            vals = []
            for r in rows:
                try:
                    vals.append(float(r[col]))
                except (TypeError, ValueError):
                    pass
            if vals:
                stats[col] = {"count": len(vals), "sum": sum(vals),
                              "avg": round(sum(vals) / len(vals), 4),
                              "min": min(vals), "max": max(vals)}
        return {"rows": len(rows), "numeric_stats": stats}
    if kind == "rag":
        return {"recall": str(ctx.tool("memory_recall", {"query": text}))[:3000],
                "ecosystem": str(ctx.tool("ecosystem_status", {}))[:1500]}
    if kind == "summary":
        sents = [s.strip() for s in re.split(r"[.!؟\n]+", text) if s.strip()]
        return {"summary": " ".join(sents[:3]), "sentences": len(sents),
                "chars": len(text)}
    if kind == "exec":
        cmd = args.get("command") or "echo peacock-exec-ok"
        return {"command": cmd, "output": str(ctx.tool("laptop_shell", {"command": cmd}))[:3000]}
    raise ValueError(f"unknown handler {kind}")


# Small real probe per agent (deterministic; doc/memory probes write real
# uniquely-named artifacts, drafts stay local, nothing is sent/published).
PROBES = {
    "gmail": {"input": "آخر رسائل"},
    "github": {"input": "مستودعاتي"},
    "internet": {"input": "Peacock AI bots Egypt"},
    "file_inspector": {"args": {"path": "."}},
    "reviewer": {"args": {"code": "def add(a, b):\n    return a + b\n"}},
    "debugger": {"args": {"traceback": 'Traceback:\n  File "app.py", line 3\nValueError: bad input'}},
    "app_builder": {"args": {"name": "probe-app"}},
    "tester": {"args": {"command": "echo peacock-test-ok"}},
    "drive": {"input": "ملفاتي"},
    "calendar": {"input": "مواعيدي"},
    "word": {"input": "فقرة اختبار من فريق بيكوك السبعة وثلاثين"},
    "excel": {"input": "جدول اختبار"},
    "powerpoint": {"input": "عرض اختبار"},
    "pdf": {"input": "ملف اختبار"},
    "android": {"args": {"manifest": '<manifest package="com.peacock.probe"><uses-permission android:name="android.permission.INTERNET"/></manifest>'}},
    "desktop": {"input": "برنامج سطح مكتب"},
    "frontend": {"args": {"html": '<html dir="rtl"><head><title>بيكوك</title></head><body><h1>أهلًا</h1></body></html>'}},
    "backend": {"args": {"code": "@app.get('/health')\ndef health():\n    return {'ok': True}\n"}},
    "database": {"args": {"sql": "CREATE TABLE clients (id INTEGER PRIMARY KEY, name TEXT);"}},
    "devops": {"args": {"dockerfile": "FROM python:3.12\nEXPOSE 8080\nCMD [\"python\",\"app.py\"]\n"}},
    "security": {"args": {"code": "import os\nos.system('echo hi')\n"}},
    "memory": {"input": "بيكوك"},
    "scheduler": {"input": "جدولي"},
    "facebook": {"input": "بنعمل بوتات واتساب للمتاجر"},
    "messenger": {"input": "عاوز بوت واتساب لمحل"},
    "messaging": {"input": "أهلًا، ده اختبار مسودة"},
    "translator": {"input": "bot application server"},
    "marketing": {"input": "بوت واتساب لمتجرك يرد على العملاء"},
    "jobs": {"input": "remote AI agent engineer EMEA"},
    "finance": {"input": "مدفوع 500 وباقي 300 ومصروف 200"},
    "customer_support": {"input": "عاوز بوت واتساب لمحل"},
    "researcher": {"input": "WhatsApp Business API pricing"},
    "planner": {"input": "ابني تطبيق حجز"},
    "architect": {"input": "بنية المنظومة"},
    "data_analyst": {"args": {"csv": "name,amount\na,10\nb,20\nc,30\n"}},
    "rag_curator": {"input": "بناء تطبيق أندرويد"},
    "summarizer": {"input": "بيكوك بيبني بوتات. الفريق 38 وكيلًا. كل وكيل له دور. الاختبار قبل التسليم."},
    "executor": {"args": {"command": "echo peacock-exec-ok"}},
}


_REDACT_RE = re.compile(
    r"((?:password|passwd|secret|token|api[_-]?key|access[_-]?key)\s*[:=]\s*['\"])"
    r"[^'\"]{4,}(['\"])"
    r"|(gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}"
    r"|sk-[A-Za-z0-9_\-]{16,}|AKIA[0-9A-Z]{16})",
    re.I,
)


def _redact(obj):
    if isinstance(obj, str):
        return _REDACT_RE.sub(
            lambda m: (m.group(1) + "***redacted***" + m.group(2))
            if m.group(1) else "***redacted***", obj)
    if isinstance(obj, dict):
        return {k: _redact(v) for k, v in obj.items()}
    if isinstance(obj, list):
        return [_redact(v) for v in obj]
    return obj


class Coordinator:
    """37-agent manager: priorities, dependencies, write conflicts,
    single-model serialisation, bounded deterministic parallelism."""

    def __init__(self, *, run_tool, classify, permission_check, call_model,
                 audit, stopped, state_dir, max_parallel=4):
        self._run_tool = run_tool
        self._classify = classify
        self._permission_check = permission_check
        self._call_model = call_model
        self._audit = audit or (lambda msg: None)
        self._stopped = stopped or (lambda: False)
        self.state_dir = Path(state_dir)
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.max_parallel = max(1, min(int(max_parallel or 4), 8))
        self._lock = threading.Lock()
        self._tick_lock = threading.Lock()
        self._model_lock = threading.Lock()  # one model slot, ever
        self._pool = ThreadPoolExecutor(max_workers=self.max_parallel,
                                        thread_name_prefix="peacock37")
        self._recover()

    # -- persistence ---------------------------------------------------
    def _file(self):
        return self.state_dir / "agents37_tasks.json"

    def _load(self):
        try:
            data = json.loads(self._file().read_text(encoding="utf-8"))
            return [t for t in data.get("tasks", []) if isinstance(t, dict)]
        except Exception:
            return []

    def _save(self, tasks):
        tmp = self._file().with_suffix(".json.tmp")
        tmp.write_text(json.dumps({"tasks": tasks[-500:]}, ensure_ascii=False),
                       encoding="utf-8")
        tmp.replace(self._file())

    def _recover(self):
        with self._lock:
            tasks = self._load()
            changed = False
            for t in tasks:
                if t.get("status") == "running":
                    t["status"] = "queued"
                    t["error"] = "interrupted by restart; requeued"
                    changed = True
            if changed:
                self._save(tasks)

    def _update(self, task_id, **fields):
        with self._lock:
            tasks = self._load()
            task = next((t for t in tasks if t.get("id") == task_id), None)
            if task is None:
                return None
            task.update(fields)
            task["updated_at"] = time.time()
            self._save(tasks)
            return dict(task)

    # -- tool gate -------------------------------------------------------
    def call_tool(self, agent, task, name, args):
        if name not in agent["tools"]:
            raise PermissionError(
                f"agent {agent['id']} may not use tool {name} (allowlist)")
        level = self._classify(name, args)
        if LEVEL_ORDER[level] > LEVEL_ORDER[agent["max_level"]]:
            raise PermissionError(
                f"agent {agent['id']} ceiling {agent['max_level']}, "
                f"tool {name} needs {level}")
        gate = self._permission_check(
            name, args,
            approved=bool(task.get("approved")),
            explicit_approved=bool(task.get("explicit_approved")),
            source=f"agents37:{agent['id']}",
        )
        if not gate.get("allowed"):
            raise _BlockedApproval(level, gate)
        out = self._run_tool(
            name, args,
            approved=bool(task.get("approved")),
            explicit_approved=bool(task.get("explicit_approved")),
            gate_checked=True, source=f"agents37:{agent['id']}",
        )
        if isinstance(out, str) and out.startswith("error"):
            raise RuntimeError(out[:600])
        return out

    # -- submission ------------------------------------------------------
    def submit(self, payload, run_now=False, schedule=False):
        payload = payload if isinstance(payload, dict) else {}
        agent_id = normalize_agent_id(payload.get("agent"))
        if agent_id not in AGENTS:
            near = difflib.get_close_matches(
                str(payload.get("agent") or "").lower(), sorted(AGENTS),
                n=3, cutoff=0.4)
            return 400, {
                "error": f"unknown agent {payload.get('agent')!r}",
                "did_you_mean": near,
                "hint": "retry once with an exact agent id from agents",
                "agents": sorted(AGENTS)}
        task = {
            "id": "a37-" + uuid.uuid4().hex[:10],
            "agent": agent_id,
            "title": _redact(str(payload.get("title") or payload.get("input") or agent_id))[:200],
            "input": _redact(str(payload.get("input") or ""))[:8000],
            "args": {k: v for k, v in
                     (_redact(payload.get("args")) or {}).items()
                     if k not in ("approved", "explicit_approved", "source")}
                    if isinstance(payload.get("args"), dict) else {},
            "project_id": str(payload.get("project_id") or "default")[:80],
            "priority": max(-5, min(10, int(payload.get("priority") or 0))),
            "depends_on": [str(x) for x in (payload.get("depends_on") or [])],
            "write_paths": [str(x) for x in (payload.get("write_paths") or [])],
            "use_model": bool(payload.get("use_model")),
            # A client can never pre-approve its own task: approval is
            # only ever set by approve() on a blocked_approval task.
            "approved": False,
            "explicit_approved": False,
            "status": "queued",
            "created_at": time.time(), "updated_at": time.time(),
            "started_at": None, "finished_at": None,
            "result": None, "error": None,
        }
        agent = AGENTS[agent_id]
        task["mutating"] = LEVEL_ORDER[agent["max_level"]] >= 1 and bool(
            task["write_paths"] or payload.get("mutating"))
        with self._lock:
            tasks = self._load()
            tasks.append(task)
            self._save(tasks)
        self._audit(f"AGENTS37 queued {task['id']} agent={agent_id} "
                    f"prio={task['priority']} deps={task['depends_on']}")
        if run_now:
            self.tick()
            task = self.get(task["id"]) or task
        elif schedule:
            self._pool.submit(self.tick)
        return 201, {"status": task["status"], "task": task}

    def submit_plan(self, payload, run_now=False):
        """Multi-agent plan: steps with local refs -> dependency ids.

        Validated as a whole before anything is queued: one bad step
        rejects the plan instead of half-running it.
        """
        payload = payload if isinstance(payload, dict) else {}
        steps = payload.get("steps") or []
        if not isinstance(steps, list) or not steps:
            return 400, {"error": "steps required",
                         "hint": 'steps:[{"ref":"a","agent":"github",'
                                 '"input":"..."},{"ref":"b",'
                                 '"agent":"summarizer",'
                                 '"depends_on":["a"]}]'}
        refs = {str(st.get("ref") or i) for i, st in enumerate(steps)
                if isinstance(st, dict)}
        for i, st in enumerate(steps):
            if not isinstance(st, dict) or not normalize_agent_id(
                    st.get("agent")):
                near = difflib.get_close_matches(
                    str((st or {}).get("agent") or "").lower(),
                    sorted(AGENTS), n=3, cutoff=0.4)
                return 400, {"error": f"step {i}: unknown agent "
                                      f"{(st or {}).get('agent')!r}",
                             "did_you_mean": near,
                             "agents": sorted(AGENTS)}
            for d in st.get("depends_on") or []:
                if str(d) not in refs and self.get(str(d)) is None:
                    return 400, {"error": f"step {i}: depends_on {d!r} "
                                          "is not a step ref in this plan"}
        ref_to_id, created = {}, []
        for i, step in enumerate(steps):
            step = dict(step) if isinstance(step, dict) else {}
            deps = []
            for d in step.get("depends_on") or []:
                deps.append(ref_to_id.get(str(d), str(d)))
            step["depends_on"] = deps
            step.setdefault("project_id", payload.get("project_id") or "default")
            code, out = self.submit(step, run_now=False)
            if code >= 400:
                return code, out
            ref = str(step.get("ref") or i)
            ref_to_id[ref] = out["task"]["id"]
            created.append(out["task"])
        if run_now:
            # Synchronous: tick until every plan task is terminal or
            # parked for approval, so the caller (the model) receives
            # real results in this same turn and can build on them.
            ids = [t["id"] for t in created]
            for _ in range(64):
                self.tick()
                states = [(self.get(i) or {}).get("status") for i in ids]
                if all(st in ("done", "error", "cancelled",
                              "blocked_approval") for st in states):
                    break
            created = [self.get(i) or t for i, t in zip(ids, created)]
            status = ("done" if all(t.get("status") == "done"
                                    for t in created) else "partial")
            return 201, {"status": status, "tasks": created,
                         "refs": ref_to_id}
        self._pool.submit(self.tick)
        return 201, {"status": "queued", "tasks": created,
                     "refs": ref_to_id}

    def get(self, task_id):
        return next((t for t in self._load() if t.get("id") == task_id), None)

    def list_tasks(self, status=None, agent=None):
        tasks = self._load()
        if status:
            tasks = [t for t in tasks if t.get("status") == status]
        if agent:
            tasks = [t for t in tasks if t.get("agent") == agent]
        return tasks

    def approve(self, payload):
        payload = payload if isinstance(payload, dict) else {}
        task = self.get(str(payload.get("id") or ""))
        if task is None:
            return 404, {"error": "task not found"}
        if task["status"] != "blocked_approval":
            return 409, {"error": f"task is {task['status']}", "task": task}
        if not payload.get("approved") and not payload.get("explicit_approved"):
            return 200, {"task": self._update(task["id"], status="cancelled",
                                              error="rejected by user")}
        self._update(task["id"], status="queued", approved=True,
                     explicit_approved=bool(payload.get("explicit_approved")))
        self._pool.submit(self.tick)
        return 200, {"status": "queued", "task": self.get(task["id"])}

    def cancel(self, task_id):
        task = self.get(task_id)
        if task is None:
            return 404, {"error": "task not found"}
        if task["status"] in ("done", "error", "cancelled"):
            return 409, {"error": f"task already {task['status']}", "task": task}
        return 200, {"task": self._update(task_id, status="cancelled")}

    # -- scheduling --------------------------------------------------------
    def _eligible(self, tasks):
        by_id = {t["id"]: t for t in tasks}
        running = [t for t in tasks if t.get("status") == "running"]
        busy_projects = {t.get("project_id") for t in running if t.get("mutating")}
        busy_paths = {p for t in running for p in (t.get("write_paths") or [])}
        model_busy = any(t.get("use_model") for t in running)
        ready = []
        for t in tasks:
            if t.get("status") != "queued":
                continue
            deps = [by_id.get(d) for d in t.get("depends_on") or []]
            if any(d is None or d.get("status") in ("error", "cancelled")
                   for d in deps):
                ready.append(("blocked_dependency", t))
                continue
            if any(d.get("status") != "done" for d in deps):
                continue
            if t.get("mutating") and t.get("project_id") in busy_projects:
                continue
            if busy_paths & set(t.get("write_paths") or []):
                continue
            if t.get("use_model") and model_busy:
                continue
            ready.append(("run", t))
        ready.sort(key=lambda x: (-int(x[1].get("priority") or 0),
                                  x[1].get("created_at") or 0))
        return ready

    def tick(self, max_tasks=None):
        """Run eligible tasks: deterministic in parallel, model serial."""
        with self._tick_lock:
            return self._tick_locked(max_tasks)

    def _tick_locked(self, max_tasks=None):
        if self._stopped():
            return {"ran": [], "stopped": True}
        ran = []
        limit = max_tasks or (self.max_parallel * 4)
        for _ in range(limit):
            with self._lock:
                tasks = self._load()
                ready = self._eligible(tasks)
                if not ready:
                    break
                kind, task = ready[0]
                if kind == "blocked_dependency":
                    task["status"] = "error"
                    task["error"] = "dependency failed/cancelled/missing"
                    task["finished_at"] = time.time()
                    self._save(tasks)
                    ran.append({"id": task["id"], "status": "error"})
                    continue
                # claim a batch of conflict-free deterministic tasks, or
                # a single model task
                batch = []
                claimed_projects, claimed_paths = set(), set()
                for k, t in ready:
                    if k != "run":
                        continue
                    if t.get("use_model"):
                        if not batch:
                            batch = [t]
                        break
                    if t.get("mutating") and t.get("project_id") in claimed_projects:
                        continue
                    if claimed_paths & set(t.get("write_paths") or []):
                        continue
                    batch.append(t)
                    if t.get("mutating"):
                        claimed_projects.add(t.get("project_id"))
                    claimed_paths |= set(t.get("write_paths") or [])
                    if len(batch) >= self.max_parallel:
                        break
                for t in batch:
                    t["status"] = "running"
                    t["started_at"] = time.time()
                self._save(tasks)
                batch = [dict(t) for t in batch]
            if len(batch) == 1:
                ran.append(self._execute(batch[0]))
            else:
                futures = [self._pool.submit(self._execute, t) for t in batch]
                ran.extend(f.result() for f in futures)
        return {"ran": ran, "stopped": self._stopped()}

    def _execute(self, task):
        agent = AGENTS[task["agent"]]
        try:
            if self._stopped():
                self._update(task["id"], status="queued")
                return {"id": task["id"], "status": "queued"}
            deps = []
            for dep_id in task.get("depends_on") or []:
                dep = self.get(dep_id)
                if dep and dep.get("status") == "done":
                    deps.append({"agent": dep.get("agent"),
                                 "result": dep.get("result")})
            result = _handler(agent["handler"],
                              Ctx(self, agent, task, deps=deps))
            if deps and isinstance(result, dict):
                result = dict(result)
                result["based_on"] = [d["agent"] for d in deps]
            if task.get("use_model"):
                with self._model_lock:  # single model slot
                    reply = self._call_model(
                        [
                            {"role": "system", "content": agent["role_prompt"]},
                            {"role": "user", "content": (
                                f"المهمة: {task['input'] or task['title']}\n"
                                + (f"نتائج الوكلاء السابقين:\n"
                                 f"{json.dumps(deps, ensure_ascii=False, default=str)[:4000]}\n"
                                 if deps else "")
                                + f"أدلة الأدوات الحتمية:\n"
                                f"{json.dumps(result, ensure_ascii=False, default=str)[:6000]}\n"
                                "لخّص النتيجة والخطوة التالية بالأدلة بس، بلا اختراع.")},
                        ],
                        700, f"agents37:{agent['id']}",
                    )
                result = {"evidence": result,
                          "model_reply": str(reply.get("content") or "")[:4000],
                          "model_latency_s": reply.get("latency_s")}
            _cur = self.get(task["id"]) or {}
            if _cur.get("status") == "cancelled":
                self._audit(f"AGENTS37 cancelled {task['id']} agent={agent['id']}")
                return {"id": task["id"], "status": "cancelled"}
            self._update(task["id"], status="done", result=result,
                         error=None, finished_at=time.time())
            self._audit(f"AGENTS37 done {task['id']} agent={agent['id']}")
            return {"id": task["id"], "status": "done"}
        except _BlockedApproval as e:
            self._update(task["id"], status="blocked_approval",
                         error=f"approval required level {e.level}",
                         result={"permission": e.gate})
            return {"id": task["id"], "status": "blocked_approval"}
        except Exception as e:
            self._update(task["id"], status="error", error=str(e)[:600],
                         finished_at=time.time())
            self._audit(f"AGENTS37 error {task['id']} agent={agent['id']}: {e}")
            return {"id": task["id"], "status": "error"}

    def probe_all(self):
        """Run every agent's real deterministic probe; report evidence."""
        results = {}
        for agent_id in AGENTS:
            code, out = self.submit(
                {"agent": agent_id, "title": f"probe {agent_id}",
                 "project_id": "agents37-probe", **PROBES[agent_id]},
                run_now=True)
            task = out.get("task") or {}
            results[agent_id] = {
                "status": task.get("status"),
                "error": task.get("error"),
                "evidence": json.dumps(task.get("result"), ensure_ascii=False,
                                       default=str)[:500],
            }
        return results

    def status(self):
        tasks = self._load()
        by_status, by_agent = {}, {}
        for t in tasks:
            by_status[t.get("status")] = by_status.get(t.get("status"), 0) + 1
            by_agent[t.get("agent")] = by_agent.get(t.get("agent"), 0) + 1
        return {
            "version": VERSION,
            "agents_count": len(AGENTS),
            "agents": {aid: {"name_ar": a["name_ar"], "max_level": a["max_level"],
                             "tools": a["tools"], "description": a["description"]}
                       for aid, a in AGENTS.items()},
            "coordinator": {
                "max_parallel_deterministic": self.max_parallel,
                "model_serialised": True,
                "write_conflict_guard": True,
                "dependencies": True,
                "priorities": True,
            },
            "tasks": {"total": len(tasks), "by_status": by_status,
                      "by_agent": by_agent},
            "stopped": self._stopped(),
        }


class _BlockedApproval(Exception):
    def __init__(self, level, gate):
        super().__init__(f"approval required level {level}")
        self.level = level
        self.gate = gate
