#!/usr/bin/env python3
"""会话/任务分叉 Live 验收 — spec docs/superpowers/specs/archive/2026-09-18-conversation-task-fork-design.md §8。

覆盖场景:
  V1 chat fork 基础：分叉点前缀拷贝（消息 id 全新 + origin_msg_id 溯源 / seq 原值 / 正文一致）
     + 标题递增 + 详情透出 forkedFromConvId
  V2 分支上下文衔接：分支内基于继承前文提问命中内容；源会话消息数不受影响
  V3 L1 继承：源 L1 行按压缩点语义落库构造两种分叉点——压缩点之后（far_summary 原样继承、
     mid_answers/folded/summarized 全部重映射为子会话真实 id）/ 压缩点之前（far_summary 置空、
     无悬空 id）
  V4 校验拒绝：跨会话 messageId / 不存在 messageId / streaming 锚点 / 缺失 body / 空白 /
     数字 messageId（BFF 协变为字符串→消息不存在）→ HTTP 400 orch_fork_not_allowed
  V5 task fork 文件态隔离：task 会话分叉后 checkoutPath 绑定独立 worktree（/workspace/wt-*）
  V6 task_board 继承：快照 message_id 落前缀内则拷贝（新 id + 重映射 + 同 revision/items/时间戳），
     前缀外不拷贝
  V7 分支内续跑：在 completed 锚点分叉 → 子会话拷贝的 assistant 置 interrupted →
     子会话内 resumeMessageId 续跑至 completed（源锚点保持 completed）

人工步骤（手动执行）:
  1. 开关关闭：Nacos agent.fork.enabled=false → python scripts/sync_nacos.py
     → python scripts/start.py --restart orchestrator → 期望 400 orch_fork_not_allowed
     → 恢复 agent.fork.enabled=true 并重启 orchestrator
  2. V5 沙箱文件语义：在沙箱抽屉确认新分支 fork-*、子会话内文件可见、
     子会话改动不回写源 checkout、源会话新改动不进子 checkout

V3/V6 说明：源会话的派生状态行（L1 / task_board）由脚本按真实消息 id 落库构造，用于确定性地
覆盖「压缩点前后」「前缀内外」两种分叉点；分叉继承本身仍走真实 HTTP 链路。

用法:
  python3 scripts/verify_conversation_fork_live.py
环境变量:
  GATEWAY_URL（默认 http://127.0.0.1:8000）
  MYSQL_HOST / MYSQL_PORT / MYSQL_USER / MYSQL_PASSWORD / MYSQL_DATABASE
    （默认 127.0.0.1 / 3306 / root / root123 / sunshine_chat）
  FORK_WORKSPACE_ID（V5 task 场景必填）
  TURN_TIMEOUT_SEC（单轮 SSE 上限，默认 300）
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import time
import uuid
from collections import deque
from datetime import datetime
from typing import Any

try:
    import requests
except ImportError:
    print("请先安装: pip install -r scripts/requirements.txt", file=sys.stderr)
    sys.exit(1)

GATEWAY_URL = os.environ.get("GATEWAY_URL", "http://127.0.0.1:8000").rstrip("/")
TIMEOUT_SEC = int(os.environ.get("TURN_TIMEOUT_SEC", "300"))
MYSQL = {
    "host": os.environ.get("MYSQL_HOST", "127.0.0.1"),
    "port": int(os.environ.get("MYSQL_PORT", "3306")),
    "user": os.environ.get("MYSQL_USER", "root"),
    "password": os.environ.get("MYSQL_PASSWORD", "root123"),
    "database": os.environ.get("MYSQL_DATABASE", "sunshine_chat"),
}
FORK_ERROR_KEY = "orch_fork_not_allowed"
RESULTS: list[tuple[str, bool, str]] = []


def record(name: str, passed: bool, detail: str = "") -> None:
    RESULTS.append((name, bool(passed), detail))
    print(f"  {'✅ PASS' if passed else '❌ FAIL'}: {name}" + (f" — {detail}" if detail else ""))


def sql_escape(value: str) -> str:
    return value.replace("\\", "\\\\").replace("'", "\\'")


def mysql_run(query: str) -> str:
    """执行 SQL 返回原始 stdout（不 strip，避免空首列被吞掉导致列错位）。"""
    mysql = shutil.which("mysql")
    if not mysql:
        raise RuntimeError("mysql client not found in PATH")
    proc = subprocess.run(
        [mysql, "-h", MYSQL["host"], "-P", str(MYSQL["port"]),
         "-u", MYSQL["user"], f"-p{MYSQL['password']}", MYSQL["database"], "-N", "-B", "-e", query],
        capture_output=True, text=True, timeout=30,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"MySQL failed: {proc.stderr or proc.stdout}")
    return proc.stdout


def sql_rows(query: str) -> list[list[str]]:
    lines = mysql_run(query).split("\n")
    while lines and lines[-1] == "":
        lines.pop()
    return [line.split("\t") for line in lines]


def sql_scalar(query: str) -> str | None:
    rows = sql_rows(query)
    return rows[0][0] if rows else None


def unwrap(body: Any) -> Any:
    return body.get("data") if isinstance(body, dict) and body.get("data") is not None else body


def auth_json(method: str, path: str, body: dict | None, token: str | None = None) -> dict:
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    resp = requests.request(method, f"{GATEWAY_URL}{path}", headers=headers, json=body, timeout=30)
    resp.raise_for_status()
    return resp.json()


def preflight_gateway() -> None:
    try:
        requests.get(f"{GATEWAY_URL}/api/auth/login", timeout=5)
    except requests.RequestException as exc:
        raise RuntimeError(
            f"Gateway 不可达: {GATEWAY_URL} ({exc}). 请先 python scripts/start.py"
        ) from exc


def create_conversation(token: str, kind: str = "chat", workspace_id: str | None = None) -> str:
    body: dict[str, Any] = {"kind": kind}
    if workspace_id:
        body["workspaceId"] = workspace_id
    conv = auth_json("POST", "/api/conversations", body, token)
    conv_id = unwrap(conv).get("id")
    if not conv_id:
        raise RuntimeError(f"create conversation failed: {conv}")
    return str(conv_id)


def setup_auth(kind: str = "chat", workspace_id: str | None = None) -> tuple[str, str, str]:
    """注册 + 登录 + 建会话 → (token, conversationId, userId)。网关按 Bearer 注入身份头。"""
    user = f"fork_{datetime.now():%H%M%S%f}"
    password = "password123"
    reg = auth_json("POST", "/api/auth/register",
                    {"username": user, "password": password, "nickname": "ForkVerify"})
    if reg.get("code") != 200:
        raise RuntimeError(f"register failed: {reg}")
    login = auth_json("POST", "/api/auth/login", {"username": user, "password": password})
    data = login.get("data") or {}
    token = data.get("token")
    user_id = data.get("userId") or ""
    if login.get("code") != 200 or not token:
        raise RuntimeError(f"login failed: {login}")
    return str(token), create_conversation(str(token), kind, workspace_id), str(user_id)


def stream_chat(token: str, conversation_id: str, *, content: str | None = None,
                resume_message_id: str | None = None, mode: str = "fast") -> None:
    """POST /api/chat/stream 并排空到终态；消息 id 与状态一律查详情，不从 SSE 解析。"""
    body: dict[str, Any] = {"conversationId": conversation_id}
    if resume_message_id:
        body["resumeMessageId"] = resume_message_id
    else:
        body["content"] = content
        body["executionMode"] = mode
    with requests.post(
        f"{GATEWAY_URL}/api/chat/stream",
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
        json=body, stream=True, timeout=TIMEOUT_SEC,
    ) as resp:
        resp.raise_for_status()
        deque(resp.iter_lines(decode_unicode=True), maxlen=0)


def fetch_conversation(token: str, conversation_id: str) -> dict:
    """详情接口同时用于元数据与最近消息窗口（task 5 条 / chat 10 条）。"""
    return unwrap(auth_json("GET", f"/api/conversations/{conversation_id}", None, token))


def conversation_messages(conv: dict) -> list[dict]:
    msgs = conv.get("messages") or []
    return sorted([m for m in msgs if isinstance(m, dict)], key=lambda m: m.get("seq") or 0)


def last_assistant(conv: dict) -> dict | None:
    assistants = [m for m in conversation_messages(conv) if m.get("role") == "assistant"]
    return assistants[-1] if assistants else None


def wait_message_status(token: str, conversation_id: str, message_id: str,
                        expected: str, timeout: float = 180.0) -> dict | None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        for msg in conversation_messages(fetch_conversation(token, conversation_id)):
            if msg.get("id") == message_id:
                if msg.get("status") == expected:
                    return msg
                break
        time.sleep(1.0)
    return None


def post_fork(token: str, conversation_id: str, body: Any) -> requests.Response:
    return requests.post(
        f"{GATEWAY_URL}/api/conversations/{conversation_id}/fork",
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
        json=body, timeout=60,
    )


def assert_fork_rejected(token: str, conversation_id: str, body: Any, label: str) -> tuple[bool, str]:
    resp = post_fork(token, conversation_id, body)
    error_key = None
    try:
        error_key = (resp.json() or {}).get("errorKey")
    except ValueError:
        pass
    ok = resp.status_code == 400 and (error_key == FORK_ERROR_KEY or FORK_ERROR_KEY in resp.text)
    return ok, f"{label}=HTTP {resp.status_code}/{error_key or resp.text[:60]}"


def parse_id_list(raw: str | None) -> list[str]:
    if not raw or raw == "NULL":
        return []
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        return []
    return [str(i) for i in data] if isinstance(data, list) else []


def parse_id_map(raw: str | None) -> dict[str, str]:
    if not raw or raw == "NULL":
        return {}
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        return {}
    return {str(k): str(v) for k, v in data.items()} if isinstance(data, dict) else {}


def v1_chat_fork_basic() -> None:
    token, src, _ = setup_auth("chat")
    stream_chat(token, src, content="记住一个事实：内部项目代号是 ORION-7788。只回答收到。")
    stream_chat(token, src, content="再说一句：这个代号不要外传。只回答明白。")
    src_conv = fetch_conversation(token, src)
    src_title = src_conv.get("title") or ""
    anchor = next((m for m in conversation_messages(src_conv) if m.get("role") == "assistant"), None)
    if not anchor:
        record("V1 chat fork 基础", False, "源会话无 assistant 消息，无法取分叉点")
        return
    # 分叉要求锚点已落库 completed；SSE 流结束不代表异步终态写已完成，必须等状态观测到
    if not wait_message_status(token, src, anchor["id"], "completed"):
        record("V1 chat fork 基础", False, f"锚点未在超时内落库 completed: {anchor['id']}")
        return
    prefix = [m for m in conversation_messages(src_conv) if (m.get("seq") or 0) <= (anchor.get("seq") or 0)]

    resp = post_fork(token, src, {"messageId": anchor["id"]})
    if resp.status_code != 200:
        record("V1 chat fork 基础", False, f"fork HTTP {resp.status_code} {resp.text[:120]}")
        return
    child_id = str(unwrap(resp.json()).get("id") or "")
    child_conv = fetch_conversation(token, child_id)
    child_msgs = conversation_messages(child_conv)

    src_ids = {m["id"] for m in prefix}
    ids_ok = bool(child_msgs) and all(c["id"] not in src_ids for c in child_msgs)
    seq_ok = [c.get("seq") for c in child_msgs] == [m.get("seq") for m in prefix]
    body_ok = [c.get("content") for c in child_msgs] == [m.get("content") for m in prefix]
    origin_rows = sql_rows(
        f"SELECT origin_msg_id FROM chat_message WHERE conversation_id='{sql_escape(child_id)}' ORDER BY seq ASC")
    origin_ok = [r[0] for r in origin_rows] == [m["id"] for m in prefix]
    title_ok = child_conv.get("title") == f"{src_title} 2"
    tag_ok = child_conv.get("forkedFromConvId") == src
    record("V1 chat fork 基础", all([ids_ok, seq_ok, body_ok, origin_ok, title_ok, tag_ok]),
           f"len={len(child_msgs)} ids={ids_ok} seq={seq_ok} body={body_ok} "
           f"origin={origin_ok} title={title_ok} tag={tag_ok}")


def v2_branch_context_continuity() -> None:
    token, src, _ = setup_auth("chat")
    stream_chat(token, src, content="记住：内部项目代号是 ORION-7788。只回答收到。")
    stream_chat(token, src, content="附加信息：代号仅在内部使用。只回答明白。")
    src_conv = fetch_conversation(token, src)
    anchor = next((m for m in conversation_messages(src_conv) if m.get("role") == "assistant"), None)
    if not anchor:
        record("V2 分支上下文衔接", False, "源会话无 assistant 消息")
        return
    # 同上：锚点终态未落库时分叉会被 400 拒绝
    if not wait_message_status(token, src, anchor["id"], "completed"):
        record("V2 分支上下文衔接", False, f"锚点未在超时内落库 completed: {anchor['id']}")
        return
    before = len(conversation_messages(src_conv))

    resp = post_fork(token, src, {"messageId": anchor["id"]})
    if resp.status_code != 200:
        record("V2 分支上下文衔接", False, f"fork HTTP {resp.status_code} {resp.text[:120]}")
        return
    child_id = str(unwrap(resp.json()).get("id") or "")
    stream_chat(token, child_id, content="刚才让你记住的项目代号是什么？只回答代号。")
    answer = (last_assistant(fetch_conversation(token, child_id)) or {}).get("content") or ""
    answered = "ORION-7788" in answer
    src_untouched = len(conversation_messages(fetch_conversation(token, src))) == before
    record("V2 分支上下文衔接", answered and src_untouched,
           f"answer_hit={answered} src_untouched={src_untouched}")


def _fork_l1_case(token: str, src: str, anchor_id: str, *, expected_summary: str,
                  expected_folded: int, expected_mid_key: str | None, mid_marker: str,
                  label: str) -> bool:
    resp = post_fork(token, src, {"messageId": anchor_id})
    if resp.status_code != 200:
        print(f"    {label}: fork HTTP {resp.status_code} {resp.text[:120]}")
        return False
    child_id = str(unwrap(resp.json()).get("id") or "")
    rows = sql_rows(
        "SELECT far_summary, far_folded_msg_ids, far_summarized_msg_ids, mid_answers, near_n, mid_n "
        f"FROM conversation_context_l1 WHERE conv_id='{sql_escape(child_id)}'")
    if not rows:
        print(f"    {label}: 子会话无 L1 行")
        return False
    far_summary, folded_raw, summarized_raw, mid_raw, near_n, mid_n = rows[0][:6]
    child_ids = {r[0] for r in sql_rows(
        f"SELECT id FROM chat_message WHERE conversation_id='{sql_escape(child_id)}'")}
    folded = parse_id_list(folded_raw)
    summarized = parse_id_list(summarized_raw)
    mid = parse_id_map(mid_raw)

    no_dangling = all(i in child_ids for i in folded + summarized) and all(k in child_ids for k in mid)
    summary_ok = far_summary == expected_summary
    folded_ok = len(folded) == expected_folded
    mid_ok = len(mid) == (1 if expected_mid_key else 0) and all(v == mid_marker for v in mid.values())
    n_ok = near_n == "3" and mid_n == "5"
    print(f"    {label}: summary={far_summary!r} folded={len(folded)} summarized={len(summarized)} "
          f"mid={len(mid)} near/mid_n={near_n}/{mid_n} no_dangling={no_dangling}")
    return no_dangling and summary_ok and folded_ok and mid_ok and n_ok


def v3_l1_inheritance() -> None:
    token, src, user_id = setup_auth("chat")
    stream_chat(token, src, content="第一轮：记录测试标记 ALPHA。只回答收到。")
    stream_chat(token, src, content="第二轮：记录测试标记 BETA。只回答明白。")
    msgs = conversation_messages(fetch_conversation(token, src))
    if len(msgs) < 4:
        record("V3 L1 继承", False, f"源会话消息不足 4 条（实际 {len(msgs)}）")
        return
    m1, m2, m3, m4 = (msgs[i]["id"] for i in range(4))
    # L1 行按真实消息 id 构造，且两次分叉都要求锚点终态已落库；先等最后一轮 completed
    if not wait_message_status(token, src, m4, "completed"):
        record("V3 L1 继承", False, f"源会话 m4 未在超时内落库 completed: {m4}")
        return
    far_marker = f"FAR-{uuid.uuid4().hex[:8]}"
    mid_marker = f"MID-{uuid.uuid4().hex[:8]}"
    # 压缩点语义：folded/summarized = 已折叠进 far_summary 的前缀（m1..m3）；m4 为 live 轮次
    folded_json = json.dumps([m1, m2, m3], ensure_ascii=False)
    mid_answers_json = json.dumps({m4: mid_marker}, ensure_ascii=False)
    mysql_run(
        "DELETE FROM conversation_context_l1 WHERE conv_id='{c}';"
        "INSERT INTO conversation_context_l1 (conv_id, user_id, tenant_id, mid_answers, far_summary, "
        "far_folded_msg_ids, far_summarized_msg_ids, near_n, mid_n, updated_at) VALUES "
        "('{c}','{u}','default','{mid}','{far}','{folded}','{folded}',3,5,NOW(3))".format(
            c=sql_escape(src), u=sql_escape(user_id), mid=sql_escape(mid_answers_json),
            far=sql_escape(far_marker), folded=sql_escape(folded_json)))

    after_ok = _fork_l1_case(token, src, m4, expected_summary=far_marker, expected_folded=3,
                             expected_mid_key=m4, mid_marker=mid_marker, label="压缩点之后 fork@m4")
    if not wait_message_status(token, src, m1, "completed"):
        record("V3 L1 继承", False, f"源会话 m1 未在超时内落库 completed: {m1}")
        return
    before_ok = _fork_l1_case(token, src, m1, expected_summary="", expected_folded=1,
                              expected_mid_key=None, mid_marker=mid_marker, label="压缩点之前 fork@m1")
    record("V3 L1 继承", after_ok and before_ok, f"压缩点之后={after_ok} 压缩点之前={before_ok}")


def v4_rejections() -> None:
    token, src, _ = setup_auth("chat")
    stream_chat(token, src, content="你好，只回答一句。")
    other = create_conversation(token, "chat")
    stream_chat(token, other, content="另一个会话，只回答一句。")
    other_msgs = conversation_messages(fetch_conversation(token, other))

    cases = [
        assert_fork_rejected(token, src, {"messageId": other_msgs[0]["id"]}, "跨会话 messageId"),
        assert_fork_rejected(token, src, {"messageId": "no-such-message-id"}, "不存在 messageId"),
        assert_fork_rejected(token, src, {}, "缺失 body"),
        assert_fork_rejected(token, src, {"messageId": "   "}, "空白 messageId"),
        # BFF 的 ForkConversationRequest.messageId 是 String，Jackson 把数字协变为 "123"，
        # 故这里走的是「消息不存在」分支，并非 orchestrator 的 instanceof String 守卫（那由单测覆盖）
        assert_fork_rejected(token, src, {"messageId": 123}, "数字 messageId（BFF 协变为字符串→消息不存在）"),
    ]
    stream_conv = create_conversation(token, "chat")
    stream_chat(token, stream_conv, content="流式拒绝测试，只回答一句。")
    anchor = last_assistant(fetch_conversation(token, stream_conv))
    if anchor:
        if not wait_message_status(token, stream_conv, anchor["id"], "completed"):
            cases.append((False, f"streaming 锚点未在超时内落库 completed: {anchor['id']}"))
        else:
            # 终态已观测到，再翻 streaming 不会被后台 commitFinal 回写覆盖
            mysql_run(f"UPDATE chat_message SET status='streaming' WHERE id='{sql_escape(anchor['id'])}'")
            cases.append(assert_fork_rejected(token, stream_conv, {"messageId": anchor["id"]}, "streaming 锚点"))
            mysql_run(f"UPDATE chat_message SET status='completed' WHERE id='{sql_escape(anchor['id'])}'")

    failed = [detail for ok, detail in cases if not ok]
    record("V4 校验拒绝", not failed, "; ".join(failed) or "跨会话/不存在/缺失/空白/数字/streaming 全部 400")


def v5_task_worktree_isolation() -> None:
    workspace_id = os.environ.get("FORK_WORKSPACE_ID")
    if not workspace_id:
        record("V5 task fork 文件态隔离", False, "未设置 FORK_WORKSPACE_ID（task worktree 场景必填）")
        return
    token, src, _ = setup_auth("task", workspace_id)
    stream_chat(token, src, content="只回答收到。")
    conv = fetch_conversation(token, src)
    anchor = last_assistant(conv)
    if not anchor:
        record("V5 task fork 文件态隔离", False, "task 会话无 assistant 消息")
        return
    # task 详情窗口仅 5 条，仍需先观测锚点终态，否则分叉被 400 拒绝
    if not wait_message_status(token, src, anchor["id"], "completed"):
        record("V5 task fork 文件态隔离", False, f"锚点未在超时内落库 completed: {anchor['id']}")
        return
    resp = post_fork(token, src, {"messageId": anchor["id"]})
    if resp.status_code != 200:
        record("V5 task fork 文件态隔离", False, f"fork HTTP {resp.status_code} {resp.text[:160]}")
        return
    child_id = str(unwrap(resp.json()).get("id") or "")
    child_checkout = fetch_conversation(token, child_id).get("checkoutPath") or ""
    parent_checkout = conv.get("checkoutPath") or ""
    distinct = bool(child_checkout) and child_checkout != parent_checkout
    worktree_ok = child_checkout.startswith("/workspace/wt-")
    record("V5 task fork 文件态隔离", distinct and worktree_ok,
           f"child_checkout={child_checkout} parent_checkout={parent_checkout or '(空)'} distinct={distinct}"
           "（分支名 fork-* / 文件可见性 / 双向不回流见脚本头人工步骤）")


def _task_board_probe(where: str) -> list[list[str]]:
    return sql_rows(
        "SELECT id, message_id, revision, MD5(CAST(items_json AS CHAR)), "
        "ROUND(UNIX_TIMESTAMP(created_at)*1000), ROUND(UNIX_TIMESTAMP(updated_at)*1000) "
        f"FROM task_board WHERE {where}")


def v6_task_board_inheritance() -> None:
    token, src, user_id = setup_auth("chat")
    stream_chat(token, src, content="第一轮，只回答收到。")
    stream_chat(token, src, content="第二轮，只回答明白。")
    msgs = conversation_messages(fetch_conversation(token, src))
    if len(msgs) < 4:
        record("V6 task_board 继承", False, f"源会话消息不足 4 条（实际 {len(msgs)}）")
        return
    m3, m4 = msgs[2]["id"], msgs[3]["id"]
    items_a = json.dumps([{"content": "V6-快照A", "status": "pending"}], ensure_ascii=False)
    items_b = json.dumps([{"content": "V6-快照B", "status": "pending"}], ensure_ascii=False)
    mysql_run(
        "DELETE FROM task_board WHERE message_id IN ('{m3}','{m4}');"
        "INSERT INTO task_board (id, message_id, conversation_id, tenant_id, user_id, revision, items_json, "
        "created_at, updated_at) VALUES "
        "('{id_a}','{m3}','{src}','default','{u}',7,'{items_a}',NOW(3),NOW(3)),"
        "('{id_b}','{m4}','{src}','default','{u}',8,'{items_b}',NOW(3),NOW(3))".format(
            m3=sql_escape(m3), m4=sql_escape(m4), src=sql_escape(src), u=sql_escape(user_id),
            id_a=uuid.uuid4().hex, id_b=uuid.uuid4().hex,
            items_a=sql_escape(items_a), items_b=sql_escape(items_b)))
    source_row = _task_board_probe(f"message_id='{sql_escape(m3)}'")[0]

    resp = post_fork(token, src, {"messageId": m3})  # 前缀 m1..m3 → 仅快照 A 进入
    if resp.status_code != 200:
        record("V6 task_board 继承", False, f"fork HTTP {resp.status_code} {resp.text[:120]}")
        return
    child_id = str(unwrap(resp.json()).get("id") or "")
    copied = _task_board_probe(f"conversation_id='{sql_escape(child_id)}'")
    mapped_child_msg = sql_scalar(
        f"SELECT id FROM chat_message WHERE conversation_id='{sql_escape(child_id)}' "
        f"AND origin_msg_id='{sql_escape(m3)}'")
    count_ok = len(copied) == 1
    fields_ok = count_ok and [
        copied[0][1], copied[0][2], copied[0][3], copied[0][4], copied[0][5]
    ] == [mapped_child_msg, source_row[2], source_row[3], source_row[4], source_row[5]]
    new_id_ok = count_ok and copied[0][0] != source_row[0]
    record("V6 task_board 继承", count_ok and fields_ok and new_id_ok,
           f"child_rows={len(copied)} 只拷贝前缀内={count_ok} 字段重映射={fields_ok} 新 id={new_id_ok}")


def v7_resume_in_branch() -> None:
    token, src, _ = setup_auth("chat")
    stream_chat(token, src, content="写三句话介绍你自己。")
    anchor = last_assistant(fetch_conversation(token, src))
    if not anchor:
        record("V7 分支内续跑兼容", False, "源会话无 assistant 消息")
        return
    # 分叉契约要求 completed 锚点：SSE 流结束不等同异步终态已落库，必须观测到状态后再分叉
    if not wait_message_status(token, src, anchor["id"], "completed"):
        record("V7 分支内续跑兼容", False, f"源 assistant 未在超时内落库 completed: {anchor['id']}")
        return

    resp = post_fork(token, src, {"messageId": anchor["id"]})
    if resp.status_code != 200:
        record("V7 分支内续跑兼容", False, f"fork HTTP {resp.status_code} {resp.text[:120]}")
        return
    child_id = str(unwrap(resp.json()).get("id") or "")
    # 拷贝行状态随源锚点为 completed（ForkMaterializer 单事务 INSERT，HTTP 返回时已提交），
    # 且子会话刚建、无流在跑，故此处翻 interrupted 是确定性夹具、不与后台 commitFinal 竞争：
    # 产品无「置消息为 interrupted」入口，只能直接改库构造「分支内拷贝的 interrupted assistant」。
    copied = last_assistant(fetch_conversation(token, child_id))
    if not copied:
        record("V7 分支内续跑兼容", False, "子会话无拷贝 assistant")
        return
    mysql_run(f"UPDATE chat_message SET status='interrupted' WHERE id='{sql_escape(copied['id'])}'")

    try:
        stream_chat(token, child_id, resume_message_id=copied["id"])
    except requests.RequestException as exc:
        record("V7 分支内续跑兼容", False, f"resume SSE 失败: {exc}")
        return
    final = wait_message_status(token, child_id, copied["id"], "completed")
    src_status = sql_scalar(f"SELECT status FROM chat_message WHERE id='{sql_escape(anchor['id'])}'")
    record("V7 分支内续跑兼容", final is not None and src_status == "completed",
           f"branch_status={final.get('status') if final else 'timeout'} src_status={src_status}")


def main() -> int:
    print("== 会话/任务分叉 Live 验收 ==")
    print(f"Gateway={GATEWAY_URL} MySQL={MYSQL['host']}:{MYSQL['port']}/{MYSQL['database']}")
    try:
        preflight_gateway()
    except RuntimeError as exc:
        print(f"  ❌ FAIL: {exc}", file=sys.stderr)
        return 1

    started = time.time()
    for scenario in (v1_chat_fork_basic, v2_branch_context_continuity, v3_l1_inheritance,
                     v4_rejections, v5_task_worktree_isolation, v6_task_board_inheritance,
                     v7_resume_in_branch):
        print(f"\n--- {scenario.__name__} ---")
        try:
            scenario()
        except Exception as exc:  # 单项异常不阻断其余场景，计入 FAIL
            record(scenario.__name__, False, f"异常: {exc}")

    failed = [name for name, passed, _ in RESULTS if not passed]
    print(f"\n== 汇总: {len(RESULTS) - len(failed)}/{len(RESULTS)} PASS, 耗时 {time.time() - started:.0f}s ==")
    print("人工步骤（手动执行）："
          "① agent.fork.enabled=false → sync_nacos.py → start.py --restart orchestrator → 期望 400 → 恢复；"
          "② V5 沙箱抽屉确认 fork-* 分支 / 文件可见 / 双向不回流")
    if failed:
        print("FAIL: " + ", ".join(failed), file=sys.stderr)
        return 1
    print("✅ ALL PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
