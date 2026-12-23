#!/usr/bin/env python3
"""Publish task claims as one JSON file per card.

The remote main branch is the lock registry. Mutations are created with Git
plumbing and pushed as ordinary fast-forward commits; local worktrees and
uncommitted product changes are never touched.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

CLAIMS_PREFIX = "docs/dispatch/claims"
BOARD_PATH = "docs/dispatch/BOARD.md"
SCHEMA_VERSION = 1
OPEN = "open"
RUNNING = "running"
REVIEW = "review"
BLOCKED = "blocked"
DONE = "done"
RELEASED = "released"
ACTIVE = {RUNNING, REVIEW, BLOCKED}
STATUSES = {OPEN, RUNNING, REVIEW, BLOCKED, DONE, RELEASED}
STATUS_ZH = {
    OPEN: "可领取",
    RUNNING: "执行中",
    REVIEW: "待复核",
    BLOCKED: "阻塞",
    DONE: "已核销",
    RELEASED: "已释放",
}
CARD_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$")


class DispatchError(Exception):
    pass


def utc_now() -> str:
    return dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def run_git(repo: Path, args: list[str], *, input_text: str | None = None,
            env: dict[str, str] | None = None, check: bool = True) -> subprocess.CompletedProcess:
    full_env = os.environ.copy()
    full_env["GIT_TERMINAL_PROMPT"] = "0"
    if env:
        full_env.update(env)
    result = subprocess.run(
        ["git", "-C", str(repo), *args],
        input=input_text.encode("utf-8") if input_text is not None else None,
        capture_output=True,
        env=full_env,
    )
    result.stdout = result.stdout.decode("utf-8")
    result.stderr = result.stderr.decode("utf-8")
    if check and result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()
        raise DispatchError(f"git {' '.join(args)} failed: {detail}")
    return result


def find_repo(explicit: str | None) -> Path:
    if explicit:
        repo = Path(explicit).expanduser().resolve()
    else:
        repo = Path.cwd()
    result = run_git(repo, ["rev-parse", "--show-toplevel"])
    return Path(result.stdout.strip())


def card_path(card_id: str) -> str:
    validate_card_id(card_id)
    return f"{CLAIMS_PREFIX}/{card_id}.json"


def validate_card_id(card_id: str) -> None:
    if not CARD_RE.fullmatch(card_id) or card_id in {".", ".."}:
        raise DispatchError("卡号只能含字母、数字、点、下划线和连字符，长度 1–80")


def fetch_base(repo: Path, remote: str, branch: str, offline: bool) -> str:
    if not offline:
        run_git(repo, ["fetch", "--no-tags", remote, branch])
        rev = "FETCH_HEAD"
    else:
        rev = f"refs/remotes/{remote}/{branch}"
    return run_git(repo, ["rev-parse", rev]).stdout.strip()


def read_blob(repo: Path, base: str, path: str) -> str:
    return run_git(repo, ["show", f"{base}:{path}"]).stdout


def validate_claim(data: dict, expected_id: str) -> None:
    if data.get("schema_version") != SCHEMA_VERSION:
        raise DispatchError(f"{expected_id}: unsupported schema_version")
    if data.get("id") != expected_id:
        raise DispatchError(f"{expected_id}: id does not match filename")
    if data.get("status") not in STATUSES:
        raise DispatchError(f"{expected_id}: invalid status")
    if not isinstance(data.get("title"), str) or not data["title"].strip():
        raise DispatchError(f"{expected_id}: title is required")
    if not isinstance(data.get("updated_at"), str):
        raise DispatchError(f"{expected_id}: updated_at is required")
    if not isinstance(data.get("history"), list) or not data["history"]:
        raise DispatchError(f"{expected_id}: history must be a non-empty list")
    if not isinstance(data.get("evidence"), list):
        raise DispatchError(f"{expected_id}: evidence must be a list")
    if data["status"] in ACTIVE:
        if not data.get("owner"):
            raise DispatchError(f"{expected_id}: active claim requires owner")
        if not data.get("branch"):
            raise DispatchError(f"{expected_id}: active claim requires branch")
        if not data.get("scope"):
            raise DispatchError(f"{expected_id}: active claim requires write scope")


def load_claims(repo: Path, base: str) -> dict[str, dict]:
    result = run_git(repo, ["ls-tree", "-r", "--name-only", base, "--", CLAIMS_PREFIX])
    paths = [line for line in result.stdout.splitlines() if line.endswith(".json")]
    claims: dict[str, dict] = {}
    for path in paths:
        expected_id = Path(path).stem
        try:
            data = json.loads(read_blob(repo, base, path))
        except json.JSONDecodeError as exc:
            raise DispatchError(f"{path}: invalid JSON: {exc}") from exc
        validate_claim(data, expected_id)
        claims[expected_id] = data
    return claims


def md(value: object) -> str:
    return str(value if value is not None else "—").replace("|", "\\|").replace("\n", " ")


def evidence_text(claim: dict) -> str:
    values = [item.get("value", "") for item in claim.get("evidence", []) if isinstance(item, dict)]
    return "<br>".join(md(value) for value in values[-3:]) or "—"


def render_table(claims: list[dict]) -> list[str]:
    lines = [
        "| 卡号 | 状态 | 负责人 | 分支 | 更新时间 UTC | 标题 | 最近证据 |",
        "|---|---|---|---|---|---|---|",
    ]
    for claim in sorted(claims, key=lambda item: item["id"]):
        lines.append(
            "| {id} | {status} | {owner} | {branch} | {updated} | {title} | {evidence} |".format(
                id=md(claim["id"]),
                status=STATUS_ZH[claim["status"]],
                owner=md(claim.get("owner")),
                branch=md(claim.get("branch")),
                updated=md(claim.get("updated_at")),
                title=md(claim["title"]),
                evidence=evidence_text(claim),
            )
        )
    if len(lines) == 2:
        lines.append("| — | — | — | — | — | 暂无记录 | — |")
    return lines


def render_board(claims: dict[str, dict], base: str) -> str:
    current = [c for c in claims.values() if c["status"] in {OPEN, RUNNING, REVIEW, BLOCKED}]
    finished = [c for c in claims.values() if c["status"] in {DONE, RELEASED}]
    lines = [
        "# 任务领取看板",
        "",
        "> 本文件由 `docs/dispatch/dispatch.py` 基于一卡一 JSON 自动生成，请勿手改。",
        "> 领取、进展、阻塞、释放和核销以 `docs/dispatch/claims/` 为准；只有已推送到远端 main 的记录生效。",
        "> 卡定义和验收边界仍见 `docs/上线任务板.md`。",
        "",
        "## 可领取与进行中",
        "",
        *render_table(current),
        "",
        "## 已完成或释放",
        "",
        *render_table(finished),
        "",
        "常用命令（在任意 NoteCore worktree 中执行）：",
        "",
        "```bash",
        "python3 docs/dispatch/dispatch.py list",
        "python3 docs/dispatch/dispatch.py claim <卡号> --title <标题> --scope '<写入路径>'",
        "python3 docs/dispatch/dispatch.py update <卡号> --status done --evidence '<报告或运行链接>'",
        "```",
        "",
    ]
    return "\n".join(lines)


def validate_board(repo: Path, base: str, claims: dict[str, dict]) -> None:
    expected = render_board(claims, base)
    actual = read_blob(repo, base, BOARD_PATH)
    if actual != expected:
        raise DispatchError("BOARD.md is stale; rerun a dispatch mutation to regenerate it")


def default_owner() -> str | None:
    return os.environ.get("OPENCODE_SESSION_ID") or os.environ.get("AGENT_SESSION_ID")


def current_branch(repo: Path) -> str:
    result = run_git(repo, ["branch", "--show-current"], check=False)
    return result.stdout.strip() if result.returncode == 0 else ""


def add_event(claim: dict, now: str, event: dict) -> None:
    claim["updated_at"] = now
    claim["revision"] = int(claim.get("revision", 0)) + 1
    claim.setdefault("history", []).append({"at": now, **event})


def open_claim(card_id: str, args, base: str, now: str) -> dict:
    return {
        "schema_version": SCHEMA_VERSION,
        "id": card_id,
        "parent": args.parent,
        "title": args.title,
        "status": OPEN,
        "owner": None,
        "branch": None,
        "worktree": None,
        "base": base,
        "scope": args.scope or [],
        "depends_on": args.depends_on or [],
        "created_at": now,
        "updated_at": now,
        "revision": 1,
        "evidence": [],
        "last_note": args.note or "",
        "history": [{"at": now, "status": OPEN, "note": args.note or "registered"}],
    }


def claim_claim(old: dict | None, card_id: str, args, repo: Path, base: str,
                now: str, claims: dict[str, dict], remote: str) -> dict:
    if old and old["status"] not in {OPEN, RELEASED}:
        raise DispatchError(
            f"{card_id} is {old['status']} by {old.get('owner') or 'unknown'}; "
            "do not claim it. Use show/list or ask the owner to release it."
        )
    branch = args.branch or current_branch(repo) or None
    if branch and branch != "main" and not args.adopt_existing and not args.offline:
        exists = run_git(repo, ["ls-remote", "--heads", remote, branch], check=False)
        if exists.returncode != 0:
            raise DispatchError(f"could not check remote branch {branch}: {exists.stderr.strip()}")
        if exists.stdout.strip():
            raise DispatchError(
                f"remote branch {branch} already exists; inspect its work and use --adopt-existing "
                "only when registering that existing work, or choose a new branch"
            )
    for other_id, other in claims.items():
        if other_id != card_id and other["status"] in ACTIVE and branch and other.get("branch") == branch:
            raise DispatchError(f"branch {branch} is already registered to active card {other_id}")
    if old is None:
        if not args.title:
            raise DispatchError("--title is required for a new card")
        if not args.scope:
            raise DispatchError("--scope is required; declare files or directories this card may write")
        claim = open_claim(card_id, args, base, now)
    else:
        claim = json.loads(json.dumps(old))
        claim["revision"] = int(claim.get("revision", 0)) + 1
        claim["created_at"] = old.get("created_at", now)
        claim.setdefault("evidence", [])
        claim.setdefault("history", [])
        claim["parent"] = args.parent if args.parent is not None else old.get("parent")
        claim["depends_on"] = args.depends_on if args.depends_on is not None else old.get("depends_on", [])
    claim.update({
        "status": RUNNING,
        "owner": args.owner,
        "branch": branch,
        "worktree": args.worktree or str(repo),
        "base": base,
        "scope": args.scope or old.get("scope", []) if old else args.scope,
        "last_note": args.note or "",
    })
    claim["updated_at"] = now
    claim["history"].append({
        "at": now,
        "from": old["status"] if old else None,
        "status": RUNNING,
        "owner": args.owner,
        "branch": branch,
        "base": base,
        "note": args.note or ("claimed existing open card" if old else "claimed new card"),
    })
    validate_claim(claim, card_id)
    return claim


def update_claim(old: dict | None, card_id: str, args, now: str) -> dict:
    if old is None:
        raise DispatchError(f"{card_id} does not exist; claim it first")
    if old["status"] in {DONE, RELEASED, OPEN}:
        raise DispatchError(f"cannot update {card_id} from {old['status']}; use claim or reopen")
    forced = bool(getattr(args, "force", False))
    if old.get("owner") != args.owner and not forced:
        raise DispatchError(f"{card_id} belongs to {old.get('owner')}, not {args.owner}")
    if args.status == BLOCKED and not args.note:
        raise DispatchError("blocked status requires --note with the blocker and recovery condition")
    if args.status == DONE and not args.evidence:
        raise DispatchError("done requires at least one --evidence report, run, commit, or verification link")
    claim = json.loads(json.dumps(old))
    if args.evidence:
        claim["evidence"].extend({"at": now, "owner": args.owner, "value": value} for value in args.evidence)
    if getattr(args, "scope", None):
        claim["scope"] = args.scope
    claim["status"] = args.status
    claim["last_note"] = args.note or old.get("last_note", "")
    if args.commit:
        claim["commit"] = args.commit
    add_event(claim, now, {
        "from": old["status"],
        "status": args.status,
        "owner": old.get("owner"),
        "updated_by": args.owner,
        "forced": forced,
        "commit": args.commit,
        "note": args.note or "",
        "evidence": args.evidence or [],
        "scope": claim["scope"],
    })
    validate_claim(claim, card_id)
    return claim


def release_claim(old: dict | None, card_id: str, args, now: str) -> dict:
    if old is None:
        raise DispatchError(f"{card_id} does not exist")
    if old["status"] in {DONE, RELEASED, OPEN}:
        raise DispatchError(f"{card_id} is already {old['status']}")
    previous_owner = old.get("owner")
    if not args.force and previous_owner != args.owner:
        raise DispatchError(f"{card_id} belongs to {previous_owner}; only that owner can release it")
    claim = json.loads(json.dumps(old))
    claim["status"] = RELEASED
    claim["owner"] = None
    claim["branch"] = None
    claim["worktree"] = None
    claim["last_note"] = args.reason
    add_event(claim, now, {
        "from": old["status"],
        "status": RELEASED,
        "previous_owner": previous_owner,
        "released_by": args.owner,
        "forced": bool(args.force),
        "branch": old.get("branch"),
        "note": args.reason,
    })
    return claim


def reopen_claim(old: dict | None, card_id: str, args, now: str) -> dict:
    if old is None or old["status"] != DONE:
        raise DispatchError(f"{card_id} can only be reopened from done")
    if not args.force and old.get("owner") != args.owner:
        raise DispatchError(f"{card_id} belongs to {old.get('owner')}; use --force only after integration review")
    claim = json.loads(json.dumps(old))
    claim["status"] = RUNNING
    claim["owner"] = args.owner
    claim["last_note"] = args.reason
    if args.branch:
        claim["branch"] = args.branch
    if args.scope:
        claim["scope"] = args.scope
    add_event(claim, now, {
        "from": DONE,
        "status": RUNNING,
        "owner": args.owner,
        "forced": bool(args.force),
        "note": args.reason,
    })
    validate_claim(claim, card_id)
    return claim


def commit_snapshot(repo: Path, base: str, claims: dict[str, dict], message: str) -> str:
    with tempfile.TemporaryDirectory(prefix="notecore-dispatch-index-") as directory:
        env = {"GIT_INDEX_FILE": str(Path(directory) / "index")}
        run_git(repo, ["read-tree", base], env=env)
        for card_id, claim in claims.items():
            path = card_path(card_id)
            content = json.dumps(claim, ensure_ascii=False, indent=2) + "\n"
            blob = run_git(repo, ["hash-object", "-w", "--stdin"], input_text=content).stdout.strip()
            run_git(repo, ["update-index", "--add", "--cacheinfo", f"100644,{blob},{path}"], env=env)
        board = render_board(claims, base)
        board_blob = run_git(repo, ["hash-object", "-w", "--stdin"], input_text=board).stdout.strip()
        run_git(repo, ["update-index", "--add", "--cacheinfo", f"100644,{board_blob},{BOARD_PATH}"], env=env)
        tree = run_git(repo, ["write-tree"], env=env).stdout.strip()
        commit = run_git(repo, ["commit-tree", tree, "-p", base, "-m", message], env=env).stdout.strip()
    return commit


class PushRejected(Exception):
    pass


def push_commit(repo: Path, remote: str, branch: str, commit: str) -> None:
    result = run_git(repo, ["push", "--porcelain", remote, f"{commit}:refs/heads/{branch}"], check=False)
    if result.returncode == 0:
        return
    detail = (result.stderr or result.stdout).strip()
    conflict_markers = ("non-fast-forward", "fetch first", "rejected", "cannot lock ref", "stale info")
    if any(marker in detail for marker in conflict_markers):
        raise PushRejected(detail)
    raise DispatchError(f"push failed: {detail}")


def verify_published(repo: Path, remote: str, branch: str, commit: str) -> str:
    result = run_git(repo, ["ls-remote", "--heads", remote, branch])
    remote_sha = result.stdout.split()[0] if result.stdout.strip() else ""
    if remote_sha == commit:
        return remote_sha
    run_git(repo, ["fetch", "--no-tags", remote, branch])
    ancestor = run_git(repo, ["merge-base", "--is-ancestor", commit, "FETCH_HEAD"], check=False)
    if ancestor.returncode != 0:
        raise DispatchError(f"push reported success but {commit} is not contained in remote {branch}")
    return run_git(repo, ["rev-parse", "FETCH_HEAD"]).stdout.strip()


def publish_mutation(repo: Path, args, card_id: str, action: str, mutate, commit_message: str):
    last_conflict = ""
    for attempt in range(4):
        base = fetch_base(repo, args.remote, args.main_branch, args.offline)
        claims = load_claims(repo, base)
        old = claims.get(card_id)
        now = utc_now()
        claim = mutate(old, base, now, claims) if action in {"claim", "open"} else mutate(old, now)
        validate_claim(claim, card_id)
        claims[card_id] = claim
        commit = commit_snapshot(repo, base, claims, f"dispatch: {commit_message} {card_id}")
        try:
            push_commit(repo, args.remote, args.main_branch, commit)
        except PushRejected as exc:
            last_conflict = str(exc)
            if args.offline or attempt == 3:
                break
            print(f"dispatch: remote changed, rechecking {card_id} (attempt {attempt + 2}/4)", file=sys.stderr)
            continue
        remote_sha = verify_published(repo, args.remote, args.main_branch, commit)
        return claim, commit, remote_sha
    raise DispatchError(f"could not publish after concurrent updates; re-read the board and choose another action: {last_conflict}")


def resolve_owner(args) -> str:
    owner = args.owner or default_owner()
    if not owner:
        raise DispatchError("set --owner '<agent>/<session-id>' or OPENCODE_SESSION_ID")
    return owner


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", help="any worktree in the repository; defaults to cwd")
    parser.add_argument("--remote", default="origin")
    parser.add_argument("--main-branch", default="main", help="integration branch used as the claim registry")
    parser.add_argument("--offline", action="store_true", help="read refs/remotes/<remote>/<branch> without fetching or pushing")
    sub = parser.add_subparsers(dest="command", required=True)

    list_parser = sub.add_parser("list", help="list claims from the latest remote main")
    list_parser.add_argument("--all", action="store_true")
    list_parser.add_argument("--status", choices=sorted(STATUSES))

    show_parser = sub.add_parser("show", help="show one claim as JSON")
    show_parser.add_argument("card")

    validate_parser = sub.add_parser("validate", help="validate claims and generated board")

    open_parser = sub.add_parser("open", help="register a new claimable card")
    open_parser.add_argument("card")
    open_parser.add_argument("--title", required=True)
    open_parser.add_argument("--parent")
    open_parser.add_argument("--scope", action="append")
    open_parser.add_argument("--depends-on", action="append")
    open_parser.add_argument("--note")
    open_parser.add_argument("--owner", help=argparse.SUPPRESS)

    claim_parser = sub.add_parser("claim", help="claim an open or released card and publish immediately")
    claim_parser.add_argument("card")
    claim_parser.add_argument("--title")
    claim_parser.add_argument("--parent")
    claim_parser.add_argument("--scope", action="append")
    claim_parser.add_argument("--depends-on", action="append")
    claim_parser.add_argument("--branch")
    claim_parser.add_argument("--worktree")
    claim_parser.add_argument("--note")
    claim_parser.add_argument("--owner")
    claim_parser.add_argument("--adopt-existing", action="store_true",
                             help="register an already pushed branch instead of treating it as a duplicate")

    update_parser = sub.add_parser("update", help="record progress, review, blockage, or completion")
    update_parser.add_argument("card")
    update_parser.add_argument("--status", choices=[RUNNING, REVIEW, BLOCKED, DONE], default=RUNNING)
    update_parser.add_argument("--note")
    update_parser.add_argument("--commit")
    update_parser.add_argument("--evidence", action="append")
    update_parser.add_argument("--scope", action="append", help="replace the declared write scope; record the reason in --note")
    update_parser.add_argument("--owner")
    update_parser.add_argument("--force", action="store_true",
                               help="integration update by someone other than the owner; actor is recorded")

    release_parser = sub.add_parser("release", help="release ownership so another session can claim the card")
    release_parser.add_argument("card")
    release_parser.add_argument("--reason", required=True)
    release_parser.add_argument("--owner")
    release_parser.add_argument("--force", action="store_true",
                                help="integration recovery only after checking the old session and unpushed work")

    reopen_parser = sub.add_parser("reopen", help="reopen a done card after a counterexample")
    reopen_parser.add_argument("card")
    reopen_parser.add_argument("--reason", required=True)
    reopen_parser.add_argument("--branch")
    reopen_parser.add_argument("--scope", action="append")
    reopen_parser.add_argument("--owner")
    reopen_parser.add_argument("--force", action="store_true")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        repo = find_repo(args.repo)
        if getattr(args, "card", None):
            validate_card_id(args.card)
        if args.offline and args.command not in {"list", "show", "validate"}:
            raise DispatchError("--offline is read-only; rerun without it to publish a mutation")
        if args.command == "list":
            base = fetch_base(repo, args.remote, args.main_branch, args.offline)
            claims = load_claims(repo, base)
            selected = list(claims.values())
            if args.status:
                selected = [c for c in selected if c["status"] == args.status]
            elif not args.all:
                selected = [c for c in selected if c["status"] not in {DONE, RELEASED}]
            for claim in sorted(selected, key=lambda c: c["id"]):
                print("\t".join([
                    claim["id"], claim["status"], str(claim.get("owner") or "-"),
                    str(claim.get("branch") or "-"), claim["updated_at"], claim["title"],
                ]))
            if not selected:
                print("(no matching claims)")
            return 0
        if args.command == "show":
            base = fetch_base(repo, args.remote, args.main_branch, args.offline)
            claims = load_claims(repo, base)
            if args.card not in claims:
                raise DispatchError(f"{args.card} has no claim record")
            print(json.dumps(claims[args.card], ensure_ascii=False, indent=2))
            return 0
        if args.command == "validate":
            base = fetch_base(repo, args.remote, args.main_branch, args.offline)
            claims = load_claims(repo, base)
            validate_board(repo, base, claims)
            print(f"dispatch claims valid: {len(claims)} records at {base}")
            return 0

        if args.command == "open":
            args.owner = None
            if not args.scope:
                raise DispatchError("--scope is required; declare expected write boundaries")
            def mutate(old, base, now, claims):
                if old is not None:
                    raise DispatchError(f"{args.card} already exists with status {old['status']}")
                return open_claim(args.card, args, base, now)
            claim, commit, remote_sha = publish_mutation(repo, args, args.card, "open", mutate, "open")
        elif args.command == "claim":
            args.owner = resolve_owner(args)
            def mutate(old, base, now, claims):
                return claim_claim(old, args.card, args, repo, base, now, claims, args.remote)
            claim, commit, remote_sha = publish_mutation(repo, args, args.card, "claim", mutate, "claim")
        elif args.command == "update":
            args.owner = resolve_owner(args)
            claim, commit, remote_sha = publish_mutation(
                repo, args, args.card, "update",
                lambda old, now: update_claim(old, args.card, args, now), "update",
            )
        elif args.command == "release":
            args.owner = resolve_owner(args)
            claim, commit, remote_sha = publish_mutation(
                repo, args, args.card, "release",
                lambda old, now: release_claim(old, args.card, args, now), "release",
            )
        elif args.command == "reopen":
            args.owner = resolve_owner(args)
            claim, commit, remote_sha = publish_mutation(
                repo, args, args.card, "reopen",
                lambda old, now: reopen_claim(old, args.card, args, now), "reopen",
            )
        else:
            raise DispatchError(f"unknown command {args.command}")
        print(f"{claim['id']}: {claim['status']} by {claim.get('owner') or '-'}")
        print(f"published {commit} on {args.remote}/{args.main_branch}; remote contains it at {remote_sha}")
        return 0
    except DispatchError as exc:
        print(f"dispatch: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
