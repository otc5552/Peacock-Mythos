#!/usr/bin/env python3
"""Peacock laptop browser helper.

Persistent Chrome profile on the user's laptop so logins survive restarts.
Run through the python bridge /agent/command (Tailscale-only, audit-logged)
or directly on the laptop:

  peacock-browser navigate https://mail.google.com
  peacock-browser text https://github.com
  peacock-browser login https://mail.google.com   (visible window, user signs in)
  peacock-browser screenshot https://web.whatsapp.com C:\\path\\shot.png
  peacock-browser click https://example.com "Sign in"
  peacock-browser type https://example.com "input[name=q]" "query"
  peacock-browser status

Reading is free. Sending/publishing/deleting inside an account needs the
user's approval first - the agent must show a draft and wait. Never type a
password, token or one-time code for the user; open `login` and let him
enter it himself in the visible window.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8", errors="replace")
PROFILE = Path.home() / ".peacock-mythos" / "workspace" / "browser-profile"
MAX_TEXT = 12000


def _open(pw, headed: bool):
    PROFILE.mkdir(parents=True, exist_ok=True)
    try:
        return pw.chromium.launch_persistent_context(
            str(PROFILE), channel="chrome", headless=not headed,
            args=["--no-first-run", "--disable-blink-features=AutomationControlled"],
        )
    except Exception:
        return pw.chromium.launch_persistent_context(
            str(PROFILE), headless=not headed,
            args=["--no-first-run", "--disable-blink-features=AutomationControlled"],
        )


def _page(ctx):
    return ctx.pages[0] if ctx.pages else ctx.new_page()


def _state(page) -> dict:
    try:
        text = page.inner_text("body")[:MAX_TEXT]
    except Exception:
        text = ""
    return {"url": page.url, "title": page.title(), "text": text}


def main() -> int:
    ap = argparse.ArgumentParser(prog="peacock-browser")
    sub = ap.add_subparsers(dest="cmd", required=True)
    for name in ("navigate", "text", "login"):
        p = sub.add_parser(name); p.add_argument("url")
    p = sub.add_parser("screenshot"); p.add_argument("url"); p.add_argument("out")
    p = sub.add_parser("click"); p.add_argument("url"); p.add_argument("target")
    p = sub.add_parser("type"); p.add_argument("url"); p.add_argument("selector"); p.add_argument("value")
    sub.add_parser("status")
    args = ap.parse_args()

    if args.cmd == "status":
        print(json.dumps({"profile": str(PROFILE), "exists": PROFILE.exists()},
                         ensure_ascii=False))
        return 0

    from playwright.sync_api import sync_playwright

    headed = args.cmd == "login"
    with sync_playwright() as pw:
        ctx = _open(pw, headed)
        try:
            page = _page(ctx)
            page.goto(args.url, wait_until="domcontentloaded", timeout=45000)
            page.wait_for_timeout(2500)
            if args.cmd == "login":
                print(json.dumps({"opened": page.url, "title": page.title(),
                                  "note": "visible window open; user signs in himself, "
                                          "then run text/navigate to verify"},
                                 ensure_ascii=False))
                page.wait_for_timeout(120000)
                print(json.dumps(_state(page), ensure_ascii=False))
                return 0
            if args.cmd == "click":
                try:
                    page.get_by_text(args.target, exact=False).first.click(timeout=8000)
                except Exception:
                    page.click(args.target, timeout=8000)
                page.wait_for_timeout(2000)
            elif args.cmd == "type":
                page.fill(args.selector, args.value, timeout=8000)
                page.wait_for_timeout(1000)
            elif args.cmd == "screenshot":
                page.screenshot(path=args.out, full_page=False)
                print(json.dumps({"saved": args.out, **{k: _state(page)[k]
                                 for k in ("url", "title")}}, ensure_ascii=False))
                return 0
            print(json.dumps(_state(page), ensure_ascii=False))
            return 0
        finally:
            ctx.close()


if __name__ == "__main__":
    sys.exit(main())
