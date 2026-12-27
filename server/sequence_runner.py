"""Validated MCP sequences, partitioned into dependent server steps and device segments.

This module receives the running server module explicitly, so importing it never
creates a second DeviceManager or touches the production identity database.
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import inspect
import json
import math
import time
from typing import Annotated, Literal, Union

from pydantic import ConfigDict, Field, ValidationError, create_model


MAX_DEVICE_BUDGET_MS = 25_000
PACK_BUDGET_MS = 20_000
TOOL_NAMES = frozenset({"tap", "swipe_direction", "swipe_coordinates", "input_text", "press_key",
    "open_app", "close_app", "take_screenshot", "wait", "type_into", "scroll_action", "wait_for", "show_prompt", "grid_action"})
PRIVATE_ARGS = frozenset({"password", "devicePassword", "device_id", "deviceId", "client_name", "clientName"})
_models = {}


def argument_model(name, fn):
    if fn not in _models:
        fields = {key: (p.annotation, p.default if p.default is not inspect.Parameter.empty else ...)
                  for key, p in inspect.signature(fn, eval_str=True).parameters.items()
                  if key not in {"password", "device_id"}}
        choices = {}
        if name in {"swipe_direction", "scroll_action"}:
            choices["direction"] = ("up", "down", "left", "right")
        if name == "press_key":
            choices["key"] = ("back", "home", "recents", "notifications", "quick_settings", "power", "enter")
        if name == "grid_action":
            choices["action"] = ("preview", "grid", "show", "zoom", "crop", "magnify", "tap", "click")
        if name == "scroll_action":
            choices.update(clickMethod=("auto", "tap", "click"), collectFilter=("all", "inputs", "options", "texts"))
        for key, values in choices.items():
            fields[key] = (Literal[values], fields[key][1])
        _models[fn] = create_model("Sequence_" + name, __config__=ConfigDict(
            strict=True, extra="forbid", allow_inf_nan=False, hide_input_in_errors=True),
            __doc__=(fn.__doc__ or "").split("\n\n")[0].strip(), **fields)
    return _models[fn]


def create_step_type(functions):
    variants = []
    for name in sorted(TOOL_NAMES):
        args = (create_model("Sequence_wait", __config__=ConfigDict(strict=True, extra="forbid"),
                durationMs=(Annotated[int, Field(ge=0, le=15000, strict=True)], ...))
                if name == "wait" else argument_model(name, functions[name]))
        default = ... if any(f.is_required() for f in args.model_fields.values()) else Field(default_factory=args)
        variants.append(create_model("SequenceStep_" + name, __config__=ConfigDict(extra="forbid"),
            tool=(Literal[name], ...), args=(args, default)))
    return Annotated[Union[tuple(variants)], Field(discriminator="tool")]


@dataclass
class Step:
    index: int
    tool: str
    args: dict


def _validate_business(r, tool: str, a: dict):
    if tool in {"open_app", "close_app"} and not a["packageName"].strip():
        raise r.ToolError("packageName 不能为空")
    if tool in {"swipe_direction", "scroll_action"} and a["direction"] not in {"up", "down", "left", "right"}:
        raise r.ToolError("direction 必须是 up / down / left / right")
    if tool == "press_key" and a["key"] not in {"back", "home", "recents", "notifications", "quick_settings", "power", "enter"}:
        raise r.ToolError("key 必须是 back / home / recents / notifications / quick_settings / power / enter")
    if tool == "wait_for" and all(a[k] is None for k in ("text", "id", "className")):
        raise r.ToolError("至少提供 text / id / className 之一")
    if tool == "scroll_action":
        if a["clickMethod"] not in {"auto", "tap", "click"} or a["collectFilter"] not in {"all", "inputs", "options", "texts"}:
            raise r.ToolError("clickMethod 或 collectFilter 无效")
        if a["containerBounds"] is not None and r._rect(a["containerBounds"]) is None:
            raise r.ToolError("containerBounds 格式无效")
    if tool == "swipe_coordinates":
        coords = [a[k] for k in ("startX", "startY", "endX", "endY")]
        if any(v is not None for v in coords) and not all(v is not None for v in coords):
            raise r.ToolError("startX/startY/endX/endY 要么都给，要么都不给")
        if not all(v is not None for v in coords):
            for prefix in ("start", "end"):
                if all(a[prefix + suffix] is None for suffix in ("Text", "Id", "Bounds")):
                    raise r.ToolError("请给出滑动起点和终点")
    if tool == "tap":
        items = a["targets"] if a["targets"] is not None else [a]
        if not items:
            raise r.ToolError("targets 不能为空")
        for raw in items:
            item = r._parse_tap_target(raw)
            if any(item.get(k) is not None and not isinstance(item[k], str) for k in ("text", "desc", "id", "bounds")):
                raise r.ToolError("点击文字、ID和bounds必须是字符串")
            if item.get("x") is not None and item.get("y") is not None:
                for key in ("x", "y"):
                    if type(item[key]) not in (int, float) or not math.isfinite(item[key]):
                        raise r.ToolError("点击坐标必须是有限数字")
            elif item.get("bounds"):
                r._center(item["bounds"])
            elif not (item.get("text") or item.get("desc") or item.get("id")):
                raise r.ToolError("请提供点击目标 text/desc/id、bounds 或 x/y")
    if tool == "type_into" and a["clickFirst"] and a["bounds"]:
        r._center(a["bounds"])
    if tool == "grid_action":
        action = a["action"].strip().lower()
        if action not in {"preview", "grid", "show", "zoom", "crop", "magnify", "tap", "click"}:
            raise r.ToolError("grid_action action 无效")
        total = max(1, min(20, a["rows"])) * max(1, min(20, a["cols"]))
        if action in {"zoom", "crop", "magnify", "tap", "click"} and (a["block_id"] is None or not 1 <= a["block_id"] <= total):
            raise r.ToolError("grid_action需要有效block_id")
        if a["region"] is not None:
            r._parse_region(a["region"], 10000, 10000)
    for key in ("startBounds", "endBounds"):
        if a.get(key) is not None:
            r._center(a[key])


def validate(r, steps, interval_ms, diff_mode, stop_on_error) -> list[Step]:
    if type(interval_ms) is not int or not 0 <= interval_ms <= 5000:
        raise r.ToolError("intervalMs 必须为 0–5000 的整数")
    if diff_mode not in {"final", "none", "each"}:
        raise r.ToolError("diffMode 必须是 final / none / each")
    if type(stop_on_error) is not bool:
        raise r.ToolError("stopOnError 必须为布尔值")
    if not isinstance(steps, list) or not 1 <= len(steps) <= 50:
        raise r.ToolError("steps 需要 1–50 步")
    checked = []
    for index, item in enumerate(steps, 1):
        if not isinstance(item, dict) or set(item) - {"tool", "args"}:
            raise r.ToolError(f"第 {index} 步需要 {{tool, args}}")
        name, args = item.get("tool"), item.get("args", {})
        if not isinstance(name, str) or name not in TOOL_NAMES or not isinstance(args, dict):
            raise r.ToolError(f"第 {index} 步工具或参数无效")
        if PRIVATE_ARGS.intersection(args):
            raise r.ToolError(f"第 {index} 步不能覆盖外层密码或客户端名称")
        if name == "wait":
            if set(args) != {"durationMs"} or type(args["durationMs"]) is not int or not 0 <= args["durationMs"] <= 15000:
                raise r.ToolError(f"第 {index} 步 wait.durationMs 必须为 0–15000 的整数")
            parsed = dict(args)
        else:
            fn = r._sequence_tool_functions[name]
            try:
                parsed = argument_model(name, fn).model_validate(args).model_dump()
            except ValidationError as exc:
                errors = exc.errors(include_input=False, include_url=False)
                summary = "; ".join(".".join(map(str, e["loc"])) + ": " + e["msg"] for e in errors[:3])
                raise r.ToolError(f"第 {index} 步 {name} 参数无效：{summary}") from None
            try:
                _validate_business(r, name, parsed)
            except r.ToolError as exc:
                raise r.ToolError(f"第 {index} 步 {name}：{exc}") from None
        checked.append(Step(index, name, parsed))
    return checked


def wire_step(r, step: Step, device) -> dict | None:
    name, a = step.tool, step.args
    action, params = name, {}
    if name == "tap":
        if a["targets"] is not None:
            return None
        if a["x"] is not None and a["y"] is not None:
            x, y = a["x"], a["y"]
        elif a["bounds"]:
            x, y = r._center(a["bounds"])
        else:
            return None
        action = "swipe_coordinates"
        params = {"startX": x, "startY": y, "endX": x, "endY": y,
                  "durationMs": a["durationMs"], "longPressMs": 0, "pauseMs": 0}
    elif name in {"swipe_coordinates", "swipe_direction"}:
        if any(a[k] is not None for k in ("startText", "startId", "endText", "endId")):
            return None
        keys = ("startX", "startY", "endX", "endY", "startBounds", "endBounds") if name == "swipe_coordinates" else (
            "direction", "distanceRatio", "startBounds", "endBounds")
        params = {key: a[key] for key in (*keys, "durationMs", "longPressMs", "pauseMs") if a[key] is not None}
    elif name == "input_text":
        if a["targetText"] is not None or a["targetId"] is not None:
            return None
        params = {"text": a["text"]}
    elif name == "press_key":
        params = {"key": a["key"]}
    elif name == "open_app" and not a["wait"]:
        params = {"packageName": a["packageName"]}
    elif name == "close_app" and not a["force"]:
        params = {"packageName": a["packageName"], "force": False}
    elif name == "take_screenshot":
        scale = 1.0 if a["bounds"] else float(a["scale"] or 0)
        width = max(1, round(device.screen[0] * scale)) if 0 < scale < 1 and device.screen else 0
        params = {"maxWidth": width, "quality": a["quality"]}
    elif name == "wait":
        params = dict(a)
    else:
        return None
    # Values accepted by a standalone tool but outside the native segment
    # validator retain their original behavior via the server path.
    if any(type(params.get(k)) is not int or not 0 <= params[k] <= 25000
           for k in ("durationMs", "longPressMs", "pauseMs") if k in params):
        return None
    if any(params.get(k, 0) < 0 for k in ("startX", "startY", "endX", "endY")):
        return None
    if name in {"open_app", "close_app"} and not a["packageName"].strip():
        return None
    return {"action": action, "params": params}


def estimated_ms(wire: dict) -> int:
    params, action = wire["params"], wire["action"]
    if action == "wait":
        return params["durationMs"]
    if action in {"swipe_coordinates", "swipe_direction"}:
        return sum(params.get(k, 0) for k in ("durationMs", "longPressMs", "pauseMs")) + 100
    return 5000 if action == "take_screenshot" else 1000


def _is_success(tool: str, result: dict) -> bool:
    return result.get("ok", True) is not False and not (tool in {"wait_for", "scroll_action"} and result.get("found") is False)


async def _before(r, password, device_id):
    try:
        data = await r._observe_tree(password, device_id, time.monotonic() + 2)
        return r._snapshot_of(data), None
    except Exception as exc:
        return None, str(exc) if isinstance(exc, r.UIObservationError) else r._safe_ui_reason(exc, password)


async def _after(r, password, device_id, before):
    result = {}
    try:
        data, waited, error = await r._poll_stable_tree(password, device_id,
            r._snap_sig(before) if before else None, time.monotonic(), 2000)
        result["waitedMs"] = waited
        if error:
            result["diffError"] = str(error)
        if data is not None:
            if before:
                result["diff"] = r._diff_snaps(before, r._snapshot_of(data), {"added", "removed", "changed"}, max(waited, 1))
            else:
                result["diffError"] = result.get("diffError") or "缺少操作前界面，无法生成差异"
            r._remember(r.manager.pick(device_id), data)
    except Exception as exc:
        result["diffError"] = "序列观察失败：" + r._safe_ui_reason(exc, password)
    return result


def _image_entry(r, image, images):
    content = image.to_image_content()
    images.append(content)
    return {"imageIndex": len(images), "mimeType": content.model_dump(by_alias=True).get("mimeType", "image/jpeg")}


def _ensure_session(r, device):
    if not device.alive or r.manager.devices.get(device.info.get("deviceId")) is not device:
        raise r.ToolError("序列设备连接已断开或会话已更换，已停止后续下发")


async def _server_step(r, step, password, device_id, images):
    if step.tool == "wait":
        device = r.manager.pick(device_id)
        # A local sleep alone cannot prove the device operation password. This
        # read-only command needs no UI tree, keyboard guard or special grants.
        await r.manager.send(device_id, "get_task_list", {}, password, retry_connection=False)
        deadline = time.monotonic() + step.args["durationMs"] / 1000
        while time.monotonic() < deadline:
            _ensure_session(r, device)
            await asyncio.sleep(min(.05, max(0, deadline-time.monotonic())))
        _ensure_session(r, device)
        return {"ok": True, "durationMs": step.args["durationMs"]}
    args = dict(step.args)
    if "diffParts" in args:
        args["diffParts"] = "none"  # The outer mode owns diff placement.
    result = await r._sequence_tool_functions[step.tool](password=password, device_id=device_id, **args)
    if isinstance(result, r.Image):
        return _image_entry(r, result, images)
    if isinstance(result, list):
        content, references = [], []
        for item in result:
            if isinstance(item, r.Image):
                references.append(_image_entry(r, item, images))
            elif isinstance(item, r.TextContent):
                try:
                    content.append(json.loads(item.text))
                except json.JSONDecodeError:
                    content.append(item.text)
        return {"images": references, "content": r._public_input_data(content)}
    return r._public_input_data(json.loads(result) if isinstance(result, str) else result)


def _validate_device_reply(r, data, segment, stop_on_error):
    if not isinstance(data, dict) or type(data.get("timedOut")) is not bool or type(data.get("ok")) is not bool:
        raise ValueError("invalid sequence envelope")
    replies = data.get("steps")
    if not isinstance(replies, list) or len(replies) > len(segment) or type(data.get("totalSteps")) is not int or data["totalSteps"] != len(segment):
        raise ValueError("invalid step count")
    for index, reply in enumerate(replies, 1):
        if not isinstance(reply, dict) or type(reply.get("step")) is not int or reply["step"] != index or type(reply.get("success")) is not bool:
            raise ValueError("invalid step result")
        if reply.get("action") != segment[index-1][1]["action"]:
            raise ValueError("mismatched step action")
    successes = sum(reply["success"] for reply in replies)
    if type(data.get("completedSteps")) is not int or data["completedSteps"] != successes:
        raise ValueError("invalid completion count")
    if data["ok"] != (not data["timedOut"] and successes == len(segment)):
        raise ValueError("invalid success summary")
    if len(replies) < len(segment) and not data["timedOut"]:
        if not stop_on_error or not replies or replies[-1]["success"]:
            raise ValueError("unexplained partial sequence")
    return replies


async def execute(r, password, raw_steps, device_id, interval_ms=100, diff_mode="final", stop_on_error=True):
    try:
        steps = validate(r, raw_steps, interval_ms, diff_mode, stop_on_error)
    except r.ToolError as exc:
        raise r.ToolError(r._safe_ui_reason(exc, password)) from None
    device = r.manager.pick(device_id)
    if type(device.info.get("appVersionCode")) is not int or device.info["appVersionCode"] < r.MIN_APP_VERSION_CODE:
        raise r.ToolError(r.manager._upgrade_message(device.info.get("appVersionCode")))
    started, entries, images = time.monotonic(), [], []
    token = r._sequence_active.set(True)
    session_token = r._sequence_device.set(device)
    timed_out, uncertain, initial_error = False, False, None
    initial = None
    try:
        if diff_mode == "final":
            initial, initial_error = await _before(r, password, device_id)
        cursor = 0
        while cursor < len(steps):
            step = steps[cursor]
            if cursor and steps[cursor-1].tool != "wait" and step.tool != "wait" and interval_ms:
                await asyncio.sleep(interval_ms / 1000)
            try:
                _ensure_session(r, device)
            except r.ToolError as exc:
                uncertain = True
                entries.append({"step": step.index, "tool": step.tool, "success": False,
                    "status": "not_dispatched", "reasonCode": "SEQUENCE_SESSION_LOST", "message": str(exc), "elapsedMs": 0})
                break
            wire = wire_step(r, step, device) if diff_mode != "each" else None
            if wire is not None and estimated_ms(wire) <= PACK_BUDGET_MS:
                segment, cost = [], 0
                for candidate in steps[cursor:]:
                    compiled = wire_step(r, candidate, device)
                    if compiled is None:
                        break
                    gap = interval_ms if segment and segment[-1][0].tool != "wait" and candidate.tool != "wait" else 0
                    estimate = estimated_ms(compiled)
                    if cost + gap + estimate > PACK_BUDGET_MS:
                        break
                    segment.append((candidate, compiled))
                    cost += gap + estimate
                    if candidate.tool == "take_screenshot":
                        break
                begin = time.monotonic()
                try:
                    response = await r.manager.send(device_id, "run_sequence", {
                        "steps": [wire for _, wire in segment], "intervalMs": interval_ms,
                        "stopOnError": stop_on_error, "timeoutMs": MAX_DEVICE_BUDGET_MS},
                        password, timeout=max(30, MAX_DEVICE_BUDGET_MS/1000 + 5), raw=True, retry_connection=False)
                    data = response.get("data")
                    replies = _validate_device_reply(r, data, segment, stop_on_error)
                except Exception as exc:
                    # Never fall back after dispatch: some or all actions may
                    # already have happened, including on response timeout.
                    uncertain = True
                    entries.append({"step": step.index, "tool": step.tool, "success": False,
                        "status": "unknown", "reasonCode": "SEQUENCE_OUTCOME_UNKNOWN", "message":
                        "设备序列响应未获确认，部分操作可能已完成；请检查当前界面，勿重放。" + r._safe_ui_reason(exc, password),
                        "elapsedMs": int((time.monotonic()-begin)*1000)})
                    break
                for (original, compiled), reply in zip(segment, replies):
                    entry = {"step": original.index, "tool": original.tool, "success": reply["success"],
                             "transport": "device", "elapsedMs": reply.get("elapsedMs", 0)}
                    if original.tool == "tap" and entry["success"]:
                        point = compiled["params"]
                        entry["message"] = f"已点击 ({point['startX']:.0f}, {point['startY']:.0f})"
                    elif reply.get("message"):
                        entry["message"] = r._safe_ui_reason(r.ToolError(str(reply["message"])), password)
                    if reply.get("data") is not None:
                        entry["result"] = r._public_input_data(reply["data"])
                        if original.tool == "take_screenshot" and isinstance(entry["result"], dict):
                            entry["result"].pop("image", None)
                    if original.tool == "take_screenshot" and entry["success"]:
                        try:
                            scale = 1.0 if original.args["bounds"] else float(original.args["scale"] or 0)
                            img, _, _ = await r._finish_capture(reply.get("data") or {}, device,
                                compiled["params"]["maxWidth"], scale, original.args["quality"], password, device_id)
                            entry["result"] = _image_entry(r, r._screenshot_result(img,
                                original.args["bounds"], original.args["quality"]), images)
                        except Exception as exc:
                            entry["success"] = False
                            entry.pop("result", None)
                            entry["message"] = "截图结果处理失败：" + r._safe_ui_reason(exc, password)
                    entries.append(entry)
                cursor += len(replies)
                timed_out = data["timedOut"]
                if timed_out or len(replies) < len(segment) or (stop_on_error and any(not x["success"] for x in entries[-len(replies):])):
                    break
            else:
                before, before_error = (await _before(r, password, device_id)) if diff_mode == "each" else (None, None)
                begin = time.monotonic()
                entry = {"step": step.index, "tool": step.tool, "transport": "server"}
                try:
                    result = await _server_step(r, step, password, device_id, images)
                    entry.update(success=_is_success(step.tool, result), result=result)
                except Exception as exc:
                    entry.update(success=False, message=r._safe_ui_reason(exc, password))
                    if not isinstance(exc, r.ToolError) or any(fragment in str(exc) for fragment in (
                            *r._CONN_ERRORS, "内未响应", "写入超时", "会话已更换")):
                        uncertain = True
                        entry.update(status="unknown", reasonCode="SEQUENCE_OUTCOME_UNKNOWN")
                entry["elapsedMs"] = int((time.monotonic()-begin)*1000)
                if diff_mode == "each":
                    entry.update(await _after(r, password, device_id, before))
                    if before_error:
                        entry["diffError"] = entry.get("diffError") or before_error
                entries.append(entry)
                cursor += 1
                if uncertain or (stop_on_error and not entry["success"]):
                    break
        result = {"ok": not uncertain and not timed_out and len(entries) == len(steps) and all(e["success"] for e in entries),
                  "action": "run_sequence", "completedSteps": sum(e["success"] for e in entries),
                  "totalSteps": len(steps), "timedOut": timed_out, "steps": entries}
        if uncertain:
            result["outcomeUnknown"] = True
        if diff_mode == "final":
            result.update(await _after(r, password, device_id, initial))
            if initial_error:
                result["diffError"] = result.get("diffError") or initial_error
        result["elapsedMs"] = int((time.monotonic()-started)*1000)
        return [r.TextContent(type="text", text=json.dumps(result, ensure_ascii=False)), *images]
    finally:
        r._sequence_device.reset(session_token)
        r._sequence_active.reset(token)
