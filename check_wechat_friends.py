#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
微信单删好友检测脚本（PC 端通过 ADB 控制已连接的 Android 手机）

支持双 UI 识别后端：
- uiautomator：解析 Android 原生 UI XML（适合旧版微信 / 未屏蔽无障碍树的设备）
- ocr：通过 `adb exec-out screencap -p` + RapidOCR 识别屏幕文字与像素坐标（适配新版微信如 8.0.81 在 Android 15/16 屏蔽无障碍树的情况）
- auto（默认）：优先尝试 uiautomator，若检测到微信返回空节点或被系统终止，自动无缝切换至 ocr 模式

核心安全原则：
1. 到确认转账后的输入密码步骤时，若提示输入密码（或触发 FLAG_SECURE 受保护支付密码窗口），立即判定为「未被删除」并取消转账。
2. 脚本中没有任何支付密码配置与输入逻辑，绝不输入密码、绝不完成转账。
3. 若出现包含「非好友」（及微信标准单删提示，如「你不是收款方好友」）的弹窗，判定为「已被单删」，记录完整提示文案并关闭弹窗。
4. 实时保存被单删好友名单、完整 CSV/JSON 检测结果、断点续检进度及运行日志。
"""

from __future__ import annotations

import argparse
import csv
import dataclasses
import enum
import json
import logging
import os
import random
import re
import signal
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple


# ========================== 数据结构定义 ==========================


class CheckStatus(str, enum.Enum):
    NORMAL = "未被删除"
    DELETED = "已被单删"
    ABNORMAL = "关系异常/疑似拉黑或限制"
    SKIPPED = "已跳过"
    ERROR = "检测失败"


@dataclasses.dataclass
class Rect:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return max(0, self.right - self.left)

    @property
    def height(self) -> int:
        return max(0, self.bottom - self.top)

    @property
    def center(self) -> Tuple[int, int]:
        return (self.left + self.right) // 2, (self.top + self.bottom) // 2


@dataclasses.dataclass
class UIElement:
    text: str
    content_desc: str
    resource_id: str
    class_name: str
    package: str
    clickable: bool
    enabled: bool
    selected: bool
    bounds: Rect
    confidence: float = 1.0
    source: str = "xml"  # "xml" | "ocr"

    @property
    def label(self) -> str:
        return self.text or self.content_desc


@dataclasses.dataclass
class ScreenCaptureResult:
    raw_png: bytes
    is_secure_or_black: bool
    mean_luma: float
    error_reason: str = ""
    width: int = 0
    height: int = 0


@dataclasses.dataclass
class ScreenSnapshot:
    elements: List[UIElement]
    backend: str  # "uiautomator" | "ocr"
    raw_xml: str = ""
    raw_png: bytes = b""
    is_secure_or_black: bool = False
    capture_note: str = ""
    capture_width: int = 0
    capture_height: int = 0


@dataclasses.dataclass
class FriendIdentity:
    display_name: str
    wechat_id: str = ""
    nickname: str = ""

    @property
    def friend_id(self) -> str:
        if self.wechat_id:
            return f"{self.display_name} (微信号: {self.wechat_id})"
        if self.nickname and self.nickname != self.display_name:
            return f"{self.display_name} (昵称: {self.nickname})"
        return self.display_name

    @property
    def unique_key(self) -> str:
        if self.wechat_id:
            return f"wxid:{self.wechat_id}"
        return f"name:{self.display_name}"


@dataclasses.dataclass
class CheckRecord:
    friend_id: str
    display_name: str
    wechat_id: str
    status: str
    evidence: str
    checked_at: str
    attempts: int
    error_detail: str = ""


class ADBError(RuntimeError):
    """ADB 执行或连接异常。"""


class StepTimeoutError(TimeoutError):
    """UI 操作或页面等待超时异常。"""


class NavigationError(RuntimeError):
    """微信页面导航异常。"""


# ========================== 工具函数 ==========================


BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
CONTACTS_FOOTER_RE = re.compile(r"^\d+\s*[个位個]\s*(朋友|好友|联系人|聯繫人)$")
SECTION_HEADER_RE = re.compile(r"^[A-Z#↑☆]$")
VALID_AMOUNT_RE = re.compile(r"^\d+(\.\d{1,2})?$")
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


def now_str() -> str:
    return datetime.now().strftime("%Y-%m-%d %H:%M:%S")


def sanitize_filename(name: str, max_len: int = 40) -> str:
    cleaned = re.sub(r'[\\/:*?"<>|\s]+', "_", name).strip("_")
    return (cleaned or "unknown")[:max_len]


def parse_bounds(raw: str) -> Optional[Rect]:
    match = BOUNDS_RE.search(raw or "")
    if not match:
        return None
    left, top, right, bottom = (int(v) for v in match.groups())
    return Rect(left=left, top=top, right=right, bottom=bottom)


def parse_ui_xml(xml_text: str) -> List[UIElement]:
    elements: List[UIElement] = []
    if not xml_text or not xml_text.strip():
        return elements

    start_idx = xml_text.find("<")
    if start_idx > 0:
        xml_text = xml_text[start_idx:]

    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError as exc:
        raise ADBError(f"解析 UI XML 失败: {exc}") from exc

    for node in root.iter("node"):
        bounds = parse_bounds(node.attrib.get("bounds", ""))
        if bounds is None or bounds.width <= 0 or bounds.height <= 0:
            continue
        elements.append(
            UIElement(
                text=(node.attrib.get("text") or "").strip(),
                content_desc=(node.attrib.get("content-desc") or "").strip(),
                resource_id=(node.attrib.get("resource-id") or "").strip(),
                class_name=(node.attrib.get("class") or "").strip(),
                package=(node.attrib.get("package") or "").strip(),
                clickable=node.attrib.get("clickable") == "true",
                enabled=node.attrib.get("enabled", "true") == "true",
                selected=node.attrib.get("selected") == "true",
                bounds=bounds,
                confidence=1.0,
                source="xml",
            )
        )
    return elements


def validate_transfer_amount(amount: str) -> str:
    amt = str(amount).strip()
    if not VALID_AMOUNT_RE.match(amt):
        raise ValueError(f"转账金额格式非法: {amount!r}，请填写如 '0.01' 的正数（最多两位小数）")
    if float(amt) <= 0:
        raise ValueError(f"转账金额必须大于 0，当前为: {amount!r}")
    return amt


# ========================== OCR 引擎封装 ==========================


class ScreenOCREngine:
    """延迟加载的本地 RapidOCR 引擎（支持按宽度缩放加速并将坐标还原至屏幕原始分辨率）。"""

    def __init__(self, scale_width: int = 800, min_score: float = 0.55, logger: Optional[logging.Logger] = None) -> None:
        self.scale_width = int(scale_width)
        self.min_score = float(min_score)
        self.logger = logger or logging.getLogger("wechat_checker")
        self._ocr = None
        self._cv2 = None
        self._np = None

    def _ensure_loaded(self) -> None:
        if self._ocr is not None:
            return
        try:
            import cv2  # type: ignore
            import numpy as np  # type: ignore
            from rapidocr_onnxruntime import RapidOCR  # type: ignore
        except ImportError as exc:
            raise ADBError(
                "当前需要启用截图 OCR 识别模式，但缺少依赖包。请执行: pip install rapidocr-onnxruntime opencv-python numpy"
            ) from exc

        t0 = time.monotonic()
        self._cv2 = cv2
        self._np = np
        self._ocr = RapidOCR()
        self.logger.info("RapidOCR 引擎初始化完成 (耗时 %.2fs)", time.monotonic() - t0)

    def analyze_png(self, png_bytes: bytes, crop_y_ratio: Optional[Tuple[float, float]] = None) -> Tuple[ScreenCaptureResult, List[UIElement]]:
        self._ensure_loaded()
        cv2 = self._cv2
        np = self._np

        if not png_bytes or not png_bytes.startswith(PNG_MAGIC):
            return (
                ScreenCaptureResult(
                    raw_png=png_bytes,
                    is_secure_or_black=True,
                    mean_luma=0.0,
                    error_reason="screencap 未返回有效 PNG（可能处于 FLAG_SECURE 防截屏页面）",
                ),
                [],
            )

        arr = np.frombuffer(png_bytes, dtype=np.uint8)
        img = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if img is None or img.size == 0:
            return (
                ScreenCaptureResult(
                    raw_png=png_bytes,
                    is_secure_or_black=True,
                    mean_luma=0.0,
                    error_reason="PNG 解码失败（可能处于 FLAG_SECURE 防截屏页面）",
                ),
                [],
            )

        orig_h, orig_w = img.shape[:2]
        mean_luma = float(img.mean())
        if mean_luma < 2.5:
            return (
                ScreenCaptureResult(
                    raw_png=png_bytes,
                    is_secure_or_black=True,
                    mean_luma=mean_luma,
                    error_reason=f"截屏为纯黑画面 (mean_luma={mean_luma:.2f}，通常由 FLAG_SECURE 防截屏导致)",
                    width=orig_w,
                    height=orig_h,
                ),
                [],
            )

        y_offset = 0
        roi_img = img
        if crop_y_ratio is not None:
            y1 = max(0, min(orig_h - 1, int(round(orig_h * crop_y_ratio[0]))))
            y2 = max(y1 + 1, min(orig_h, int(round(orig_h * crop_y_ratio[1]))))
            roi_img = img[y1:y2, :]
            y_offset = y1

        scale_ratio = 1.0
        infer_img = roi_img
        if self.scale_width > 0 and orig_w > self.scale_width:
            scale_ratio = orig_w / float(self.scale_width)
            target_h = max(1, int(round(roi_img.shape[0] / scale_ratio)))
            infer_img = cv2.resize(roi_img, (self.scale_width, target_h), interpolation=cv2.INTER_AREA)

        res, _ = self._ocr(infer_img)
        elements: List[UIElement] = []
        for item in res or []:
            box, text, score = item[0], str(item[1]).strip(), float(item[2])
            if not text or score < self.min_score:
                continue
            xs = [float(pt[0]) * scale_ratio for pt in box]
            ys = [float(pt[1]) * scale_ratio + y_offset for pt in box]
            left = max(0, int(round(min(xs))))
            top = max(0, int(round(min(ys))))
            right = min(orig_w, int(round(max(xs))))
            bottom = min(orig_h, int(round(max(ys))))
            if right <= left or bottom <= top:
                continue
            elements.append(
                UIElement(
                    text=text,
                    content_desc="",
                    resource_id="",
                    class_name="OCRText",
                    package="com.tencent.mm",
                    clickable=True,
                    enabled=True,
                    selected=False,
                    bounds=Rect(left=left, top=top, right=right, bottom=bottom),
                    confidence=score,
                    source="ocr",
                )
            )

        cap_res = ScreenCaptureResult(
            raw_png=png_bytes,
            is_secure_or_black=False,
            mean_luma=mean_luma,
            width=orig_w,
            height=orig_h,
        )
        return cap_res, elements

    def is_png_secure_or_black(self, png_bytes: bytes) -> bool:
        """极速判断截屏是否黑屏/防截屏（不运行 OCR，耗时 < 20ms）。"""
        self._ensure_loaded()
        if not png_bytes or not png_bytes.startswith(PNG_MAGIC):
            return True
        arr = self._np.frombuffer(png_bytes, dtype=self._np.uint8)
        img = self._cv2.imdecode(arr, self._cv2.IMREAD_COLOR)
        if img is None or img.size == 0:
            return True
        return float(img.mean()) < 2.5


# ========================== ADB 控制器 ==========================


class ADBClient:
    def __init__(
        self,
        adb_path: str = "adb",
        device_serial: str = "",
        command_timeout_sec: float = 15.0,
        remote_dump_path: str = "/sdcard/wechat_checker_ui.xml",
        ui_backend: str = "auto",
        ocr_scale_width: int = 800,
        ocr_min_score: float = 0.55,
        logger: Optional[logging.Logger] = None,
    ) -> None:
        self.adb_path = adb_path
        self.device_serial = device_serial.strip()
        self.command_timeout_sec = float(command_timeout_sec)
        self.remote_dump_path = remote_dump_path
        self.requested_backend = (ui_backend or "auto").strip().lower()
        self.active_backend = "ocr" if self.requested_backend == "ocr" else "uiautomator"
        self.logger = logger or logging.getLogger("wechat_checker")
        self.screen_width = 1080
        self.screen_height = 2400
        self.capture_width = 1080
        self.capture_height = 2400
        self.ocr_engine = ScreenOCREngine(
            scale_width=ocr_scale_width,
            min_score=ocr_min_score,
            logger=self.logger,
        )

    def _build_cmd(self, args: Sequence[str], with_device: bool = True) -> List[str]:
        cmd = [self.adb_path]
        if with_device and self.device_serial:
            cmd.extend(["-s", self.device_serial])
        cmd.extend(args)
        return cmd

    def run_proc(
        self,
        args: Sequence[str],
        timeout: Optional[float] = None,
        with_device: bool = True,
    ) -> subprocess.CompletedProcess:
        cmd = self._build_cmd(args, with_device=with_device)
        effective_timeout = timeout or self.command_timeout_sec
        try:
            return subprocess.run(
                cmd,
                capture_output=True,
                timeout=effective_timeout,
                check=False,
            )
        except FileNotFoundError as exc:
            raise ADBError(
                f"未找到 ADB 可执行文件 '{self.adb_path}'。请安装 Android Platform-Tools 并将其加入 PATH，或在 config.json 中配置 adb.adb_path。"
            ) from exc
        except subprocess.TimeoutExpired as exc:
            raise ADBError(f"ADB 命令执行超时 ({effective_timeout}s): {' '.join(cmd)}") from exc

    def run_raw(
        self,
        args: Sequence[str],
        timeout: Optional[float] = None,
        with_device: bool = True,
        check: bool = True,
    ) -> bytes:
        proc = self.run_proc(args, timeout=timeout, with_device=with_device)
        if check and proc.returncode != 0:
            stderr = proc.stderr.decode("utf-8", errors="replace").strip()
            stdout = proc.stdout.decode("utf-8", errors="replace").strip()
            cmd = self._build_cmd(args, with_device=with_device)
            raise ADBError(
                f"ADB 命令返回非零退出码 ({proc.returncode}): {' '.join(cmd)} | stderr={stderr} | stdout={stdout}"
            )
        return proc.stdout

    def run(
        self,
        args: Sequence[str],
        timeout: Optional[float] = None,
        with_device: bool = True,
        check: bool = True,
    ) -> str:
        raw = self.run_raw(args, timeout=timeout, with_device=with_device, check=check)
        return raw.decode("utf-8", errors="replace")

    def shell(self, *shell_args: str, timeout: Optional[float] = None, check: bool = True) -> str:
        return self.run(["shell", *shell_args], timeout=timeout, check=check)

    def list_devices(self) -> List[Tuple[str, str, str]]:
        output = self.run(["devices", "-l"], with_device=False)
        devices: List[Tuple[str, str, str]] = []
        for line in output.splitlines():
            line = line.strip()
            if not line or line.startswith("List of devices") or line.startswith("*"):
                continue
            parts = line.split()
            if len(parts) >= 2:
                serial = parts[0]
                state = parts[1]
                detail = " ".join(parts[2:])
                devices.append((serial, state, detail))
        return devices

    def check_connection(self, wechat_package: str = "com.tencent.mm", wake_screen: bool = True) -> Dict[str, Any]:
        version_out = self.run(["version"], with_device=False).splitlines()[0]
        self.logger.info("ADB 版本: %s", version_out)

        devices = self.list_devices()
        if not devices:
            raise ADBError("未检测到任何通过 ADB 连接的 Android 设备。请连接数据线并开启「开发者选项 -> USB 调试」。")

        online_devices = [d for d in devices if d[1] == "device"]
        if self.device_serial:
            matched = [d for d in devices if d[0] == self.device_serial]
            if not matched:
                raise ADBError(f"配置的设备序列号 '{self.device_serial}' 未连接。当前设备列表: {devices}")
            if matched[0][1] != "device":
                raise ADBError(
                    f"目标设备 '{self.device_serial}' 状态异常: {matched[0][1]}（请在手机上允许 USB 调试授权或重新插拔数据线）"
                )
            selected = matched[0]
        else:
            if not online_devices:
                states = ", ".join(f"{s}({st})" for s, st, _ in devices)
                raise ADBError(f"已检测到设备但均未就绪: {states}。请在手机屏幕点击「允许 USB 调试」。")
            if len(online_devices) > 1:
                serials = ", ".join(s for s, _, _ in online_devices)
                raise ADBError(
                    f"检测到多台已连接设备: {serials}。请通过 --device 参数或在 config.json 中指定 adb.device_serial。"
                )
            selected = online_devices[0]
            self.device_serial = selected[0]

        model = self.shell("getprop", "ro.product.model", check=False).strip()
        android_ver = self.shell("getprop", "ro.build.version.release", check=False).strip()
        wm_out = self.shell("wm", "size", check=False)
        size_matches = re.findall(r"(\d+)x(\d+)", wm_out)
        if size_matches:
            w_str, h_str = size_matches[-1]
            self.screen_width, self.screen_height = int(w_str), int(h_str)
            self.capture_width, self.capture_height = self.screen_width, self.screen_height

        pm_out = self.shell("pm", "path", wechat_package, check=False).strip()
        if not pm_out:
            raise ADBError(f"设备上未检测到微信应用 ({wechat_package})。")

        # 检查小米/HyperOS 模拟点击权限
        miui_ver = self.shell("getprop", "ro.miui.ui.version.name", check=False).strip()
        if miui_ver:
            adbinput = self.shell("getprop", "persist.security.adbinput", check=False).strip()
            if adbinput != "1":
                self.logger.warning(
                    "检测到小米/澎湃 OS (%s) 且 persist.security.adbinput=%r，若点击无反应请在「开发者选项」开启「USB 调试（安全设置）」。",
                    miui_ver,
                    adbinput,
                )

        if wake_screen:
            power_out = self.shell("dumpsys", "power", check=False)
            if "mWakefulness=Asleep" in power_out or "Display Power: state=OFF" in power_out:
                self.logger.info("检测到手机屏幕处于熄屏状态，发送唤醒按键...")
                self.keyevent(224)
                time.sleep(0.8)

        info = {
            "serial": self.device_serial,
            "model": model or "Unknown",
            "android_version": android_ver or "Unknown",
            "resolution": f"{self.screen_width}x{self.screen_height}",
            "detail": selected[2],
            "ui_backend": self.requested_backend,
        }
        self.logger.info(
            "ADB 设备检查通过: serial=%s, model=%s, Android=%s, resolution=%s, backend=%s",
            info["serial"],
            info["model"],
            info["android_version"],
            info["resolution"],
            self.requested_backend,
        )
        return info

    def px_x(self, ratio: float) -> int:
        return max(0, min(self.screen_width - 1, int(round(self.screen_width * ratio))))

    def px_y(self, ratio: float) -> int:
        return max(0, min(self.screen_height - 1, int(round(self.screen_height * ratio))))

    def map_capture_point(self, x: int, y: int) -> Tuple[int, int]:
        """将截屏/识别坐标系下的像素点按屏幕尺寸等比例映射到真实触摸输入坐标系（兼容动态分辨率/Override size）。"""
        cw = self.capture_width if self.capture_width > 0 else self.screen_width
        ch = self.capture_height if self.capture_height > 0 else self.screen_height
        if cw == self.screen_width and ch == self.screen_height:
            return int(x), int(y)
        mx = int(round((float(x) / float(cw)) * self.screen_width))
        my = int(round((float(y) / float(ch)) * self.screen_height))
        return max(0, min(self.screen_width - 1, mx)), max(0, min(self.screen_height - 1, my))

    def tap(self, x: int, y: int) -> None:
        self.logger.debug("ADB tap: (%d, %d)", x, y)
        self.shell("input", "tap", str(int(x)), str(int(y)))

    def tap_ratio(self, rx: float, ry: float) -> None:
        self.tap(self.px_x(rx), self.px_y(ry))

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 450) -> None:
        self.logger.debug("ADB swipe: (%d, %d) -> (%d, %d) in %dms", x1, y1, x2, y2, duration_ms)
        self.shell("input", "swipe", str(int(x1)), str(int(y1)), str(int(x2)), str(int(y2)), str(int(duration_ms)))

    def swipe_ratio(self, rx1: float, ry1: float, rx2: float, ry2: float, duration_ms: int = 450) -> None:
        self.swipe(self.px_x(rx1), self.px_y(ry1), self.px_x(rx2), self.px_y(ry2), duration_ms=duration_ms)

    def keyevent(self, keycode: int) -> None:
        self.logger.debug("ADB keyevent: %d", keycode)
        self.shell("input", "keyevent", str(int(keycode)))

    def press_back(self) -> None:
        self.keyevent(4)

    def press_back_batch(self, count: int, interval_sec: float = 0.19) -> None:
        """在单次 ADB Shell 调用内按间隔连发多次返回键，消除多层级回退的重复往返开销。"""
        if count <= 0:
            return
        if count == 1:
            self.press_back()
            return
        parts = []
        for idx in range(count):
            parts.append("input keyevent 4")
            if idx < count - 1:
                parts.append(f"sleep {interval_sec:.2f}")
        self.logger.debug("ADB press_back_batch: count=%d, interval=%.2fs", count, interval_sec)
        self.shell("; ".join(parts))

    def input_text(self, text: str) -> None:
        self.logger.debug("ADB input text: %s", text)
        self.shell("input", "text", text)

    def get_current_focus(self) -> str:
        # 设备端直接过滤，避免将数 MB 的完整 dumpsys window 回传到 PC
        out = self.shell("dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp=' | head -n 4", check=False)
        for line in out.splitlines():
            if "mCurrentFocus=" in line or "mFocusedApp=" in line:
                return line.strip()
        return ""

    def is_screen_awake(self) -> bool:
        power_out = self.shell("dumpsys power | grep -m 2 'mWakefulness='", check=False)
        if "mWakefulness=Asleep" in power_out or "mWakefulness=Dozing" in power_out:
            return False
        return True

    def has_secure_window_in_focus(self) -> Tuple[bool, str]:
        """检查当前前台窗口是否设置了 FLAG_SECURE（设备端单遍 awk 过滤，极低传输开销）。"""
        cmd = (
            "dumpsys window | awk '"
            "/mCurrentFocus=|mFocusedApp=/{print \"F:\" $0} "
            "/FLAG_SECURE/{print \"SEC:\" $0}'"
        )
        out = self.shell(cmd, check=False)
        focus = ""
        focused_app = ""
        has_secure = False
        for line in out.splitlines():
            if line.startswith("F:"):
                content = line[2:].strip()
                if "mCurrentFocus=" in content and not focus:
                    focus = content
                elif "mFocusedApp=" in content and not focused_app:
                    focused_app = content
            elif line.startswith("SEC:") and "FLAG_SECURE" in line:
                has_secure = True
        return has_secure, (focus or focused_app)

    def capture_screencap_png(self) -> bytes:
        proc = self.run_proc(["exec-out", "screencap", "-p"], timeout=self.command_timeout_sec)
        if proc.returncode != 0:
            return b""
        return proc.stdout

    def dump_ui_xml(self, retries: int = 2) -> str:
        last_err: Optional[Exception] = None
        for attempt in range(1, retries + 1):
            try:
                proc = self.run_proc(
                    ["shell", "uiautomator", "dump", self.remote_dump_path],
                    timeout=self.command_timeout_sec,
                )
                combined = (
                    proc.stdout.decode("utf-8", errors="replace").strip()
                    + "\n"
                    + proc.stderr.decode("utf-8", errors="replace").strip()
                ).strip()

                if proc.returncode == 137 or "Killed" in combined:
                    raise ADBError(
                        "uiautomator dump 被系统终止 (exit=137 / Killed)，常见原因是其他工具（如 GKD 特权模式 / Shizuku / ATX）占用了 UiAutomationService。"
                    )
                if "ERROR" in combined and "dumped to" not in combined:
                    raise ADBError(f"uiautomator dump 失败: {combined}")

                raw = self.run_raw(["exec-out", "cat", self.remote_dump_path], timeout=self.command_timeout_sec, check=False)
                xml_text = raw.decode("utf-8", errors="replace")
                if "<hierarchy" not in xml_text:
                    with tempfile.TemporaryDirectory() as tmpdir:
                        local_xml = os.path.join(tmpdir, "ui.xml")
                        self.run(["pull", self.remote_dump_path, local_xml], timeout=self.command_timeout_sec)
                        xml_text = Path(local_xml).read_text(encoding="utf-8", errors="replace")

                if "<hierarchy" not in xml_text:
                    raise ADBError(f"读取到的 UI XML 内容无效（长度 {len(xml_text)}），dump 输出: {combined}")
                return xml_text
            except Exception as exc:
                last_err = exc
                self.logger.debug("dump_ui_xml 第 %d/%d 次失败: %s", attempt, retries, exc)
                time.sleep(0.45)

        raise ADBError(f"连续 {retries} 次获取手机 UI XML 失败: {last_err}")

    def dump_screen(self, crop_y_ratio: Optional[Tuple[float, float]] = None) -> ScreenSnapshot:
        """
        统一获取当前屏幕 UI 元素：
        - 若配置为 ocr 或 auto 已切换为 ocr，直接使用 screencap + RapidOCR（支持 ROI 裁剪加速）；
        - 若配置为 auto 且尚未切换，先试 uiautomator，若失败或返回 0 个有效文本节点则自动切换至 ocr。
        """
        if self.active_backend == "uiautomator":
            try:
                xml_text = self.dump_ui_xml(retries=1 if self.requested_backend == "auto" else 3)
                elements = parse_ui_xml(xml_text)
                labeled_count = sum(1 for e in elements if e.label)
                if self.requested_backend == "auto" and (len(elements) == 0 or labeled_count == 0):
                    self.logger.warning(
                        "uiautomator 返回空节点/无文本节点（常见于新版微信 8.0.52+ / Android 15-16 屏蔽无障碍树），自动切换为「截图 + RapidOCR」识别模式！"
                    )
                    self.active_backend = "ocr"
                else:
                    return ScreenSnapshot(elements=elements, backend="uiautomator", raw_xml=xml_text)
            except ADBError as exc:
                if self.requested_backend == "auto":
                    self.logger.warning("uiautomator 获取失败 (%s)，自动切换为「截图 + RapidOCR」识别模式！", exc)
                    self.active_backend = "ocr"
                else:
                    raise

        # OCR 后端路径
        raw_png = self.capture_screencap_png()
        cap_res, elements = self.ocr_engine.analyze_png(raw_png, crop_y_ratio=crop_y_ratio)
        if cap_res.width > 0 and cap_res.height > 0:
            self.capture_width, self.capture_height = cap_res.width, cap_res.height
            # 若此前未读取到 wm size 或分辨率发生变化，以实际截屏尺寸对齐并按比例映射
            if self.screen_width <= 0 or self.screen_height <= 0:
                self.screen_width, self.screen_height = cap_res.width, cap_res.height
        return ScreenSnapshot(
            elements=elements,
            backend="ocr",
            raw_png=raw_png,
            is_secure_or_black=cap_res.is_secure_or_black,
            capture_note=cap_res.error_reason,
            capture_width=self.capture_width,
            capture_height=self.capture_height,
        )


# ========================== 结果存储与断点管理 ==========================


class ResultStore:
    CSV_FIELDS = [
        "friend_id",
        "display_name",
        "wechat_id",
        "status",
        "evidence",
        "checked_at",
        "attempts",
        "error_detail",
    ]

    def __init__(self, paths_cfg: Dict[str, str], device_info: Dict[str, Any], config_snapshot: Dict[str, Any]) -> None:
        self.output_dir = Path(paths_cfg["output_dir"])
        self.deleted_list_path = Path(paths_cfg["deleted_list_file"])
        self.results_csv_path = Path(paths_cfg["results_csv_file"])
        self.results_json_path = Path(paths_cfg["results_json_file"])
        self.checkpoint_path = Path(paths_cfg["checkpoint_file"])
        self.debug_xml_dir = Path(paths_cfg["debug_xml_dir"])

        for p in (
            self.output_dir,
            self.deleted_list_path.parent,
            self.results_csv_path.parent,
            self.results_json_path.parent,
            self.checkpoint_path.parent,
            self.debug_xml_dir,
        ):
            p.mkdir(parents=True, exist_ok=True)

        self.started_at = now_str()
        self.device_info = device_info
        self.config_snapshot = config_snapshot
        self.records: List[CheckRecord] = []
        self._deleted_records: List[CheckRecord] = []
        self._counts: Dict[str, int] = {status.value: 0 for status in CheckStatus}
        self.processed_keys: Set[str] = set()
        self.processed_display_names: Set[str] = set()

    @staticmethod
    def _atomic_write_text(path: Path, text: str, encoding: str = "utf-8") -> None:
        tmp = path.with_name(f"{path.name}.tmp")
        tmp.write_text(text, encoding=encoding)
        os.replace(tmp, path)

    def _rebuild_indices(self) -> None:
        self._counts = {status.value: 0 for status in CheckStatus}
        self._deleted_records = []
        for rec in self.records:
            self._counts[rec.status] = self._counts.get(rec.status, 0) + 1
            if rec.status == CheckStatus.DELETED.value:
                self._deleted_records.append(rec)

    def load_checkpoint(self, logger: logging.Logger) -> None:
        if not self.checkpoint_path.exists():
            return
        try:
            data = json.loads(self.checkpoint_path.read_text(encoding="utf-8"))
            self.processed_keys = set(data.get("processed_keys", []))
            self.processed_display_names = set(data.get("processed_display_names", []))
            self.records = []
            if self.results_json_path.exists():
                existing = json.loads(self.results_json_path.read_text(encoding="utf-8"))
                for item in existing.get("records", []):
                    self.records.append(CheckRecord(**item))
            self._rebuild_indices()
            logger.info(
                "已加载断点续检记录: 已处理标识 %d 个，历史记录 %d 条",
                len(self.processed_keys),
                len(self.records),
            )
        except Exception as exc:
            self.records = []
            self.processed_keys.clear()
            self.processed_display_names.clear()
            self._rebuild_indices()
            logger.warning("读取断点文件失败，将从空状态开始: %s", exc)

    def add_record(self, identity: FriendIdentity, record: CheckRecord) -> None:
        # 若已有同好友的历史失败记录，先移除旧失败记录再写入最新结果，避免重复
        replaced_error = False
        if record.status != CheckStatus.ERROR.value:
            before_len = len(self.records)
            self.records = [
                r
                for r in self.records
                if not (r.display_name == record.display_name and r.status == CheckStatus.ERROR.value)
            ]
            replaced_error = len(self.records) != before_len
        self.records.append(record)
        if replaced_error:
            self._rebuild_indices()
        else:
            self._counts[record.status] = self._counts.get(record.status, 0) + 1
            if record.status == CheckStatus.DELETED.value:
                self._deleted_records.append(record)
        # 仅将已确定结果的记录写入断点，检测失败（ERROR）的好友不锁死，方便后续重试或续跑重测
        if record.status != CheckStatus.ERROR.value:
            self.processed_keys.add(identity.unique_key)
            self.processed_display_names.add(identity.display_name)
        self.flush()

    def save_debug_snapshot(self, tag: str, snapshot: Optional[ScreenSnapshot]) -> Optional[Path]:
        if snapshot is None:
            return None
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        stem = f"{ts}_{sanitize_filename(tag)}"
        saved_path: Optional[Path] = None

        if snapshot.raw_xml:
            xml_path = self.debug_xml_dir / f"{stem}.xml"
            xml_path.write_text(snapshot.raw_xml, encoding="utf-8")
            saved_path = xml_path

        if snapshot.raw_png:
            png_path = self.debug_xml_dir / f"{stem}.png"
            png_path.write_bytes(snapshot.raw_png)
            saved_path = png_path

        if snapshot.backend == "ocr":
            ocr_path = self.debug_xml_dir / f"{stem}_ocr.json"
            items = [
                {
                    "text": el.text,
                    "score": round(el.confidence, 3),
                    "bounds": [el.bounds.left, el.bounds.top, el.bounds.right, el.bounds.bottom],
                }
                for el in snapshot.elements
            ]
            ocr_path.write_text(
                json.dumps(
                    {
                        "backend": snapshot.backend,
                        "is_secure_or_black": snapshot.is_secure_or_black,
                        "capture_note": snapshot.capture_note,
                        "elements": items,
                    },
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
            saved_path = ocr_path

        return saved_path

    def summary_counts(self) -> Dict[str, int]:
        counts = dict(self._counts)
        counts["总计"] = len(self.records)
        return counts

    def flush(self) -> None:
        tmp_csv = self.results_csv_path.with_name(f"{self.results_csv_path.name}.tmp")
        with tmp_csv.open("w", encoding="utf-8-sig", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(self.CSV_FIELDS)
            writer.writerows(
                (
                    r.friend_id,
                    r.display_name,
                    r.wechat_id,
                    r.status,
                    r.evidence,
                    r.checked_at,
                    r.attempts,
                    r.error_detail,
                )
                for r in self.records
            )
        os.replace(tmp_csv, self.results_csv_path)

        deleted_records = self._deleted_records
        lines = [
            f"# 微信被单删好友名单（更新时间: {now_str()}，共 {len(deleted_records)} 人）",
            "# 格式: 好友标识 | 判定状态 | 判定依据 | 检测时间",
            "",
        ]
        for rec in deleted_records:
            lines.append(f"{rec.friend_id} | {rec.status} | {rec.evidence} | {rec.checked_at}")
        self._atomic_write_text(self.deleted_list_path, "\n".join(lines) + "\n")

        def _rec_dict(r: CheckRecord) -> Dict[str, Any]:
            return {
                "friend_id": r.friend_id,
                "display_name": r.display_name,
                "wechat_id": r.wechat_id,
                "status": r.status,
                "evidence": r.evidence,
                "checked_at": r.checked_at,
                "attempts": r.attempts,
                "error_detail": r.error_detail,
            }

        payload = {
            "started_at": self.started_at,
            "updated_at": now_str(),
            "device": self.device_info,
            "summary": self.summary_counts(),
            "deleted_friends": [_rec_dict(r) for r in deleted_records],
            "records": [_rec_dict(r) for r in self.records],
            "config_snapshot": self.config_snapshot,
        }
        self._atomic_write_text(
            self.results_json_path,
            json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
        )

        ckpt = {
            "updated_at": now_str(),
            "processed_keys": sorted(self.processed_keys),
            "processed_display_names": sorted(self.processed_display_names),
        }
        self._atomic_write_text(
            self.checkpoint_path,
            json.dumps(ckpt, ensure_ascii=False, separators=(",", ":")),
        )


# ========================== 微信单删检测核心 ==========================


class WeChatFriendChecker:
    def __init__(self, config: Dict[str, Any], adb: ADBClient, store: ResultStore, logger: logging.Logger) -> None:
        self.cfg = config
        self.adb = adb
        self.store = store
        self.logger = logger

        self.transfer_amount = validate_transfer_amount(config["transfer"]["amount"])
        self.step_timeout = float(config["transfer"]["step_timeout_sec"])
        self.result_wait_timeout = float(config["transfer"]["result_wait_timeout_sec"])
        self.poll_interval = float(config["transfer"]["poll_interval_sec"])
        self.action_delay = float(config["transfer"].get("action_delay_sec", 0.45))
        self.profile_load_delay = float(config["transfer"].get("profile_load_delay_sec", 1.2))
        self.incoming_call_wait_timeout = float(config["transfer"].get("incoming_call_wait_timeout_sec", 60.0))

        self.max_retries = int(config["retry"]["max_retries"])
        self.retry_delay = float(config["retry"]["retry_delay_sec"])
        delay_range = config["retry"].get("between_friends_delay_range_sec", [1.5, 3.0])
        self.delay_min = float(delay_range[0])
        self.delay_max = float(delay_range[1])

        det = config["detection"]
        self.max_friends = int(det.get("max_friends", 0))
        self.scroll_to_top_on_start = bool(det.get("scroll_to_top_on_start", True))
        self.max_scroll_pages = int(det.get("max_scroll_pages", 300))
        self.scroll_start_y_ratio = float(det.get("scroll_start_y_ratio", 0.70))
        self.scroll_end_y_ratio = float(det.get("scroll_end_y_ratio", 0.42))
        self.scroll_duration_ms = int(det.get("scroll_duration_ms", 1150))
        self.save_debug_xml_on_error = bool(det.get("save_debug_xml_on_error", True))

        self.deleted_keywords: List[str] = list(det["deleted_keywords"])
        self.password_keywords: List[str] = list(det["password_keywords"])
        self.abnormal_keywords: List[str] = list(det["abnormal_keywords"])
        self.incoming_call_keywords: List[str] = list(
            det.get("incoming_call_keywords", ["邀请你视频通话", "邀请你语音通话", "正在等待对方接受邀请"])
        )
        self.skip_names: Set[str] = set(det.get("skip_names", [])) | set(det.get("skip_self_names", []))
        self.top_action_keywords: List[str] = list(
            det.get(
                "top_action_keywords",
                ["新的朋友", "仅聊天的朋友", "群聊", "标签与朋友权限", "标签", "公众号", "服务号", "企业微信联系人"],
            )
        )

        ui = config["ui"]
        self.wechat_package: str = ui.get("wechat_package", "com.tencent.mm")
        self.contacts_tab_text: str = ui.get("contacts_tab_text", "通讯录")
        self.main_tab_texts: List[str] = list(ui.get("main_tab_texts", ["微信", "通讯录", "发现", "我"]))
        self.send_message_text: str = ui.get("send_message_text", "发消息")
        self.more_function_desc_keywords: List[str] = list(ui.get("more_function_desc_keywords", ["更多功能按钮", "更多功能"]))
        self.chat_plus_button_ratios: List[Tuple[float, float]] = [
            (float(p[0]), float(p[1])) for p in ui.get("chat_plus_button_ratios", [[0.935, 0.948], [0.935, 0.922]])
        ]
        self.chat_panel_anchor_texts: List[str] = list(
            ui.get("chat_panel_anchor_texts", ["相册", "拍摄", "视频通话", "位置", "红包", "转账"])
        )
        self.transfer_entry_text: str = ui.get("transfer_entry_text", "转账")
        self.transfer_page_keywords: List[str] = list(ui.get("transfer_page_keywords", ["转账金额", "转账给", "添加转账说明"]))
        self.dialog_dismiss_texts: List[str] = list(ui.get("dialog_dismiss_texts", ["知道了", "我知道了", "确定", "取消", "关闭"]))
        self.password_cancel_labels: List[str] = list(ui.get("password_cancel_desc_or_texts", ["关闭", "取消", "返回"]))

        self._stop_requested = False
        self._last_snapshot: Optional[ScreenSnapshot] = None
        self._cached_plus_ratio: Optional[Tuple[float, float]] = None

    def _cap_w(self) -> int:
        return self.adb.capture_width if self.adb.capture_width > 0 else self.adb.screen_width

    def _cap_h(self) -> int:
        return self.adb.capture_height if self.adb.capture_height > 0 else self.adb.screen_height

    def request_stop(self) -> None:
        self._stop_requested = True

    # ---------- 基础 UI 查找与等待 ----------

    def _capture(self, crop_y_ratio: Optional[Tuple[float, float]] = None) -> ScreenSnapshot:
        snap = self.adb.dump_screen(crop_y_ratio=crop_y_ratio)
        self._last_snapshot = snap
        return snap

    def _dump(self, crop_y_ratio: Optional[Tuple[float, float]] = None) -> List[UIElement]:
        return self._capture(crop_y_ratio=crop_y_ratio).elements

    def _find_exact(
        self,
        elements: Sequence[UIElement],
        texts: Sequence[str],
        *,
        min_y: int = 0,
        max_y: Optional[int] = None,
        prefer_clickable: bool = False,
    ) -> Optional[UIElement]:
        max_y_val = max_y if max_y is not None else self._cap_h()
        target_set = set(texts)
        candidates = [
            el
            for el in elements
            if (el.text in target_set or el.content_desc in target_set)
            and el.bounds.center[1] >= min_y
            and el.bounds.center[1] <= max_y_val
        ]
        if not candidates:
            return None
        if prefer_clickable:
            clickable = [c for c in candidates if c.clickable]
            if clickable:
                return clickable[-1]
        return candidates[-1]

    def _find_contains(
        self,
        elements: Sequence[UIElement],
        keywords: Sequence[str],
        *,
        min_y: int = 0,
        max_y: Optional[int] = None,
    ) -> Optional[Tuple[UIElement, str]]:
        max_y_val = max_y if max_y is not None else self._cap_h()
        for kw in keywords:
            for el in elements:
                cy = el.bounds.center[1]
                if cy < min_y or cy > max_y_val:
                    continue
                if kw and (kw in el.text or kw in el.content_desc):
                    return el, kw
        return None

    def _wait_for_condition(
        self,
        desc: str,
        predicate,
        timeout: Optional[float] = None,
    ) -> Any:
        deadline = time.monotonic() + (timeout or self.step_timeout)
        while time.monotonic() < deadline:
            if self._stop_requested:
                raise KeyboardInterrupt("用户请求中断")
            elements = self._dump()
            res = predicate(elements)
            if res is not None and res is not False:
                return res
            time.sleep(self.poll_interval)
        raise StepTimeoutError(f"等待「{desc}」超时 ({timeout or self.step_timeout:.1f}s)")

    def _tap_element(self, el: UIElement, delay: Optional[float] = None) -> None:
        cx, cy = el.bounds.center
        tx, ty = self.adb.map_capture_point(cx, cy)
        self.adb.tap(tx, ty)
        time.sleep(self.action_delay if delay is None else delay)

    def _collect_dialog_multiline_text(self, elements: Sequence[UIElement], anchor: UIElement) -> str:
        """合并弹窗内跨行拆分的 OCR 文本（全部阈值按屏幕尺寸等比例计算）。"""
        cw, ch = self._cap_w(), self._cap_h()
        parts: List[Tuple[int, str]] = [(anchor.bounds.top, anchor.label)]
        anchor_cx = anchor.bounds.center[0]
        cur_bottom = anchor.bounds.bottom
        top_slack = max(2, int(ch * 0.004))
        max_gap = int(ch * 0.035)
        max_dx = int(cw * 0.35)
        candidates = sorted(
            [e for e in elements if e is not anchor and e.label and e.bounds.top >= anchor.bounds.top - top_slack],
            key=lambda e: e.bounds.top,
        )
        for el in candidates:
            if el.label in self.dialog_dismiss_texts:
                continue
            gap = el.bounds.top - cur_bottom
            if 0 <= gap <= max_gap and abs(el.bounds.center[0] - anchor_cx) <= max_dx:
                parts.append((el.bounds.top, el.label))
                cur_bottom = max(cur_bottom, el.bounds.bottom)
        parts.sort(key=lambda item: item[0])
        return "".join(text for _, text in parts)

    def _wait_if_incoming_call(self, elements: Sequence[UIElement]) -> bool:
        """检测微信语音/视频来电打断，若来电则暂停等待结束，避免误按返回退回桌面。"""
        hit = self._find_contains(elements, self.incoming_call_keywords)
        if hit is None:
            return False
        self.logger.warning("检测到微信通话打断（%s），暂停检测并等待通话界面结束...", hit[0].label)
        deadline = time.monotonic() + self.incoming_call_wait_timeout
        while time.monotonic() < deadline:
            if self._stop_requested:
                raise KeyboardInterrupt("用户请求中断")
            time.sleep(1.5)
            cur_els = self._dump()
            if self._find_contains(cur_els, self.incoming_call_keywords) is None:
                self.logger.info("来电界面已结束，恢复检测流程。")
                return True
        raise StepTimeoutError(f"等待微信来电界面结束超时 ({self.incoming_call_wait_timeout:.0f}s)")

    # ---------- 微信页面状态识别与恢复 ----------

    def _is_on_main_screen(self, elements: Sequence[UIElement]) -> bool:
        # 兼容 16:9 及三键导航栏机型（底部 Tab 可能位于 0.80*h ~ 0.98*h）
        bottom_min_y = int(self._cap_h() * 0.80)
        found = 0
        for tab_text in self.main_tab_texts:
            if self._find_exact(elements, [tab_text], min_y=bottom_min_y) is not None:
                found += 1
        return found >= 3

    def _is_on_contacts_tab(self, elements: Sequence[UIElement]) -> bool:
        if not self._is_on_main_screen(elements):
            return False
        ch = self._cap_h()
        bottom_min_y = int(ch * 0.80)
        tab = self._find_exact(elements, [self.contacts_tab_text], min_y=bottom_min_y)
        if tab is not None and tab.selected:
            return True
        top_max_y = int(ch * 0.18)
        top_title = self._find_exact(elements, [self.contacts_tab_text], min_y=0, max_y=top_max_y)
        return top_title is not None

    def _dismiss_password_modal_safely(self, initial_snapshot: Optional[ScreenSnapshot] = None) -> None:
        """
        绝对安全退出支付密码界面：
        不触碰任何数字键盘或确认支付按钮，仅使用返回键或关闭按钮退出。
        """
        self.logger.info("检测到密码/支付验证界面，立即安全取消转账（不输入密码）...")
        if initial_snapshot is not None and initial_snapshot.is_secure_or_black:
            # 受 FLAG_SECURE 保护时无需反复跑 OCR，按返回键后仅检测画面亮度是否恢复即可（极速）
            for _ in range(3):
                self.adb.press_back()
                time.sleep(0.45)
                raw = self.adb.capture_screencap_png()
                if not self.adb.ocr_engine.is_png_secure_or_black(raw):
                    return
            return

        for idx in range(4):
            snap = initial_snapshot if (idx == 0 and initial_snapshot is not None) else self._capture()
            has_pwd_text = self._find_contains(snap.elements, self.password_keywords) is not None
            if not has_pwd_text and not snap.is_secure_or_black:
                return

            if snap.is_secure_or_black:
                self.adb.press_back()
                time.sleep(0.45)
                continue

            close_el = self._find_exact(
                snap.elements,
                self.password_cancel_labels,
                min_y=0,
                max_y=int(self._cap_h() * 0.65),
            )
            if close_el is not None:
                self._tap_element(close_el, delay=0.4)
            else:
                self.adb.press_back()
                time.sleep(0.45)

    def _dismiss_alert_dialog(self, elements: Optional[Sequence[UIElement]] = None) -> bool:
        """关闭非支付类提示弹窗（如“非好友”提示）。"""
        els = elements if elements is not None else self._dump()
        if self._find_contains(els, self.password_keywords) is not None:
            self._dismiss_password_modal_safely()
            return True

        btn = self._find_exact(els, self.dialog_dismiss_texts, prefer_clickable=True)
        if btn is not None:
            self._tap_element(btn, delay=0.5)
            return True
        return False

    def ensure_wechat_foreground(self) -> None:
        focus = self.adb.get_current_focus()
        if self.wechat_package not in focus:
            self.logger.info("微信不在前台（当前焦点: %s），尝试拉起微信...", focus or "未知")
            self.adb.shell("monkey", "-p", self.wechat_package, "-c", "android.intent.category.LAUNCHER", "1", check=False)
            time.sleep(2.0)

    def recover_to_contacts(self, max_back_steps: int = 8) -> List[UIElement]:
        """
        安全快速返回至微信主界面的「通讯录」页，同时保持通讯录当前滚动位置。
        优化：在焦点尚未回到 LauncherUI 前，直接用轻量 dumpsys window 判断并按返回键，避免每退一步都跑全屏 OCR。
        返回到达通讯录后的当前屏 UI 元素，供调用方直接复用。
        """
        self.ensure_wechat_foreground()

        # 阶段 1：根据当前焦点 Activity 深度智能批量返回至 LauncherUI（单次 ADB 往返替代 5 轮串行）
        for fast_step in range(4):
            focus = self.adb.get_current_focus()
            if self.wechat_package not in focus:
                self.ensure_wechat_foreground()
                break
            if "LauncherUI" in focus:
                break
            batch_count = 1
            if "RemittanceUI" in focus:
                batch_count = 4
            elif "ChattingUI" in focus:
                batch_count = 2
            self.logger.debug("极速返回主界面 (%d/4, batch=%d)，当前焦点: %s", fast_step + 1, batch_count, focus)
            self.adb.press_back_batch(batch_count, interval_sec=0.19)
            time.sleep(0.24)

        # 阶段 2：在 LauncherUI 内确认是否已回到主 Tab 的「通讯录」
        for step in range(max_back_steps):
            focus = self.adb.get_current_focus()
            if self.wechat_package not in focus:
                self.ensure_wechat_foreground()

            snap = self._capture()
            elements = snap.elements

            if self._wait_if_incoming_call(elements):
                continue

            if snap.is_secure_or_black or self._find_contains(elements, self.password_keywords) is not None:
                self._dismiss_password_modal_safely(initial_snapshot=snap)
                continue

            if self._is_on_main_screen(elements):
                if not self._is_on_contacts_tab(elements):
                    bottom_min_y = int(self._cap_h() * 0.80)
                    tab = self._find_exact(elements, [self.contacts_tab_text], min_y=bottom_min_y)
                    if tab is not None:
                        self._tap_element(tab, delay=0.45)
                        elements = self._dump()
                if self._is_on_contacts_tab(elements):
                    return elements

            if self._find_contains(elements, self.deleted_keywords) or self._find_contains(elements, self.abnormal_keywords):
                self._dismiss_alert_dialog(elements)
                continue

            self.logger.debug("恢复导航至通讯录: 按返回键 (%d/%d)", step + 1, max_back_steps)
            self.adb.press_back()
            time.sleep(0.45)

        raise NavigationError("多次返回后仍无法回到微信「通讯录」界面，请确认手机已解锁并停留在微信内。")

    def scroll_contacts_to_top(self) -> None:
        """将通讯录滚动至顶部（按屏幕尺寸等比例滑动，任意顶部操作行命中或连续 2 次无变化即停止）。"""
        self.logger.info("将通讯录滚动至顶部...")
        prev_sig: List[str] = []
        unchanged = 0
        for _ in range(15):
            elements = self._dump()
            if (
                self._find_exact(elements, ["新的朋友", "仅聊天的朋友", "群聊", "标签与朋友权限", "标签", "公众号"]) is not None
                or self._find_contains(elements, self.top_action_keywords) is not None
            ):
                return
            sig = [e.text.strip() for e in elements if e.text.strip()][:6]
            if sig and sig == prev_sig:
                unchanged += 1
                if unchanged >= 2:
                    self.logger.info("通讯录顶部内容连续 2 次无变化，判定已到达顶部。")
                    return
            else:
                unchanged = 0
                prev_sig = sig
            self.adb.swipe_ratio(0.5, 0.25, 0.5, 0.82, duration_ms=260)
            time.sleep(0.4)

    # ---------- 通讯录好友提取 ----------

    def _is_top_action_label(self, txt: str) -> bool:
        if txt in self.skip_names:
            return True
        return any(kw and kw in txt for kw in self.top_action_keywords)

    def _extract_visible_contacts(self, elements: Sequence[UIElement]) -> Tuple[List[Tuple[str, UIElement]], bool]:
        """
        从当前通讯录页面精准提取真实好友列表（按纵坐标从上到下排序），并判断是否已到达列表底部。

        防误判策略（针对微信 8.0.x 真实通讯录布局）：
        1. 分区状态识别：通讯录顶部的「新的朋友」「标签与朋友权限」「群聊」「企业微信联系人」「公众号、服务号和企业号」等
           系统操作行以及「我的企业」分区全部位于真实好友分组标题（星标朋友 / A-Z / #）之上，
           只要当前屏出现顶部操作行，自动跳过首个真实好友分组标题以上的全部条目。
        2. 真实好友列坐标约束：好友备注/昵称位于头像右侧固定列（left ∈ [0.12*w, 0.35*w]），
           左侧贴边（left < 0.12*w）为分组标题，右侧（left >= 0.88*w）为 A-Z 索引栏。
        3. 好友个性签名/状态副标题过滤：同一好友行内的第二行状态文案紧贴昵称下方（间距 < 0.018*h 或中心距 < 0.042*h），
           自动归属到上一好友，不当作独立联系人。
        """
        w, h = self._cap_w(), self._cap_h()
        # 根据当前屏幕实际识别到的顶部标题栏与底部导航 Tab 动态推导可视列表边界，适配任意分辨率/长宽比/导航栏高度
        top_title = self._find_exact(elements, [self.contacts_tab_text], min_y=0, max_y=int(h * 0.18))
        bottom_tabs = [
            el for el in elements
            if el.text in self.main_tab_texts and el.bounds.center[1] >= int(h * 0.80)
        ]
        top_bound = max(int(h * 0.09), top_title.bounds.bottom + int(h * 0.012)) if top_title is not None else int(h * 0.115)
        if bottom_tabs:
            tab_top = min(t.bounds.top for t in bottom_tabs)
            bottom_bound = min(int(h * 0.91), tab_top - int(h * 0.075))
            footer_max_y = min(int(h * 0.95), tab_top - int(h * 0.03))
        else:
            bottom_bound = int(h * 0.89)
            footer_max_y = int(h * 0.93)
        right_index_bar_x = int(w * 0.88)
        section_header_max_left = int(w * 0.12)
        name_col_min_left = int(w * 0.12)
        name_col_max_left = int(w * 0.38)

        reached_bottom = False

        # 收集可视区域内的全部候选元素（排除顶部导航栏、底部 Tab 栏和右侧 A-Z 索引栏）
        in_view: List[UIElement] = []
        for el in elements:
            txt = el.text.strip()
            if not txt:
                continue
            cy = el.bounds.center[1]
            if CONTACTS_FOOTER_RE.match(txt) and top_bound <= cy <= footer_max_y:
                reached_bottom = True
                continue
            if cy < top_bound or cy > bottom_bound:
                continue
            if el.bounds.left >= right_index_bar_x:
                continue
            in_view.append(el)

        in_view.sort(key=lambda e: (e.bounds.center[1], e.bounds.left))

        # 判断当前屏是否包含顶部系统操作行（如 新的朋友 / 标签与朋友权限 / 群聊 / 公众号等）
        has_top_action_rows = any(
            self._is_top_action_label(el.text.strip()) and el.bounds.left >= name_col_min_left
            for el in in_view
        )
        # 若本屏可见顶部系统操作行，先置为“非好友区”，直到遇到首个真实好友分组标题（星标朋友 / A-Z / #）
        in_non_friend_section = has_top_action_rows

        candidates: List[Tuple[str, UIElement]] = []
        last_friend_el: Optional[UIElement] = None

        for el in in_view:
            txt = el.text.strip()
            left = el.bounds.left
            cy = el.bounds.center[1]

            # 1. 检测左侧贴边分组标题（x < 0.12*w）
            if left < section_header_max_left:
                if txt == "星标朋友" or SECTION_HEADER_RE.match(txt):
                    in_non_friend_section = False
                    last_friend_el = None
                    continue
                if "企业" in txt:
                    in_non_friend_section = True
                    last_friend_el = None
                    continue
                # 其他贴边小字（如独立字母或杂项）不作为好友
                continue

            # 2. 若仍在顶部系统操作行或「我的企业」分区内，全部跳过
            if in_non_friend_section:
                continue

            # 3. 过滤系统白名单（精确匹配，避免误伤备注含“标签/群聊”等字的真实好友）
            if txt in self.skip_names:
                continue

            # 4. 真实好友昵称/备注必须落在头像右侧的姓名列
            if left < name_col_min_left or left > name_col_max_left:
                continue

            if el.bounds.height < int(h * 0.012):
                continue

            # 5. 过滤同一好友行内的次行状态/个性签名副标题（紧贴上一好友姓名下方）
            if last_friend_el is not None:
                v_gap = el.bounds.top - last_friend_el.bounds.bottom
                cy_diff = cy - last_friend_el.bounds.center[1]
                if v_gap < int(h * 0.018) or cy_diff < int(h * 0.042):
                    self.logger.debug("忽略好友 [%s] 下的状态/副标题行: %s (gap=%d, dy=%d)", last_friend_el.text, txt, v_gap, cy_diff)
                    continue

            candidates.append((txt, el))
            last_friend_el = el

        return candidates, reached_bottom

    # ---------- 单个好友检测流程 ----------

    def _extract_profile_identity(self, fallback_name: str, elements: Sequence[UIElement]) -> FriendIdentity:
        wechat_id = ""
        nickname = ""
        for idx, el in enumerate(elements):
            t = el.text
            if not t:
                continue
            if "微信号" in t:
                after = re.split(r"微信号[：:\s]*", t, maxsplit=1)[-1].strip()
                if after:
                    wechat_id = after
                elif idx + 1 < len(elements):
                    # OCR 可能将“微信号:”与微信号拆成同一行两个框（同行高度容差按屏幕高度等比例计算）
                    nxt = elements[idx + 1]
                    if abs(nxt.bounds.center[1] - el.bounds.center[1]) < int(self._cap_h() * 0.018):
                        wechat_id = nxt.text.strip()
            elif t.lower().startswith("wechat id"):
                after = re.split(r"wechat id[：:\s]*", t, maxsplit=1, flags=re.IGNORECASE)[-1].strip()
                if after:
                    wechat_id = after
            elif t.startswith("昵称：") or t.startswith("昵称:"):
                nickname = re.split(r"昵称[：:\s]*", t, maxsplit=1)[-1].strip()
        return FriendIdentity(display_name=fallback_name, wechat_id=wechat_id, nickname=nickname)

    def _open_chat_plus_panel(self) -> List[UIElement]:
        """在聊天界面打开右下角「+」更多功能面板（OCR 模式下直接按比例坐标点击 + 下半屏局部 OCR 加速）。"""
        cw, ch = self._cap_w(), self._cap_h()
        bottom_area = int(ch * 0.75)
        panel_min_y = int(ch * 0.50)

        def is_panel_open(els: Sequence[UIElement]) -> bool:
            return self._find_contains(els, self.chat_panel_anchor_texts, min_y=panel_min_y) is not None

        if self.adb.active_backend == "uiautomator":
            els = self._dump()
            if is_panel_open(els):
                return els
            found = self._find_contains(els, self.more_function_desc_keywords, min_y=bottom_area)
            plus_el: Optional[UIElement] = found[0] if found is not None else None
            if plus_el is None:
                right_buttons = [
                    e
                    for e in els
                    if e.clickable
                    and e.bounds.center[1] >= bottom_area
                    and e.bounds.center[0] >= int(cw * 0.85)
                    and e.bounds.height <= int(ch * 0.10)
                ]
                if right_buttons:
                    right_buttons.sort(key=lambda e: e.bounds.center[0], reverse=True)
                    plus_el = right_buttons[0]
            if plus_el is not None:
                self._tap_element(plus_el, delay=0.55)
                els = self._dump()
                if is_panel_open(els):
                    return els

        # OCR 模式下直接按屏幕尺寸等比例坐标点右下角「+」，优先使用本机已命中的缓存比例
        ratios_to_try: List[Tuple[float, float]] = []
        if self._cached_plus_ratio is not None:
            ratios_to_try.append(self._cached_plus_ratio)
        for r in self.chat_plus_button_ratios:
            if r not in ratios_to_try:
                ratios_to_try.append(r)

        for rx, ry in ratios_to_try:
            self.logger.debug("按屏幕等比例坐标点击聊天「+」按钮: ratio=(%.3f, %.3f) -> (%d, %d)", rx, ry, self.adb.px_x(rx), self.adb.px_y(ry))
            self.adb.tap_ratio(rx, ry)
            time.sleep(0.55)
            els = self._dump(crop_y_ratio=(0.50, 0.98))
            if is_panel_open(els):
                self._cached_plus_ratio = (rx, ry)
                return els

        raise StepTimeoutError("在聊天界面未能打开右下角「+」更多功能面板")

    def _open_transfer_from_chat(self) -> Tuple[Optional[Tuple[CheckStatus, str]], List[UIElement]]:
        """
        在聊天界面点击「+」并进入「转账」。
        返回 (early_result, transfer_page_elements)，复用到下一步避免重复 OCR。
        """
        els = self._open_chat_plus_panel()

        panel_min_y = int(self._cap_h() * 0.50)
        transfer_el: Optional[UIElement] = None
        for page in range(2):
            if page > 0:
                els = self._dump(crop_y_ratio=(0.50, 0.98))
            transfer_el = self._find_exact(els, [self.transfer_entry_text], min_y=panel_min_y)
            if transfer_el is not None:
                break
            if page == 0:
                self.adb.swipe_ratio(0.82, 0.78, 0.18, 0.78, duration_ms=280)
                time.sleep(0.45)

        if transfer_el is None:
            return (CheckStatus.SKIPPED, "聊天扩展面板未找到「转账」入口（可能为企业微信/特殊账号）"), []

        cx, cy = transfer_el.bounds.center
        ch = self._cap_h()
        tap_y = max(panel_min_y, cy - int(ch * 0.025)) if transfer_el.source == "ocr" else cy
        tx, ty = self.adb.map_capture_point(cx, tap_y)
        self.adb.tap(tx, ty)
        time.sleep(0.65)

        def wait_transfer_or_alert(cur_els: Sequence[UIElement]):
            hit_del = self._find_contains(cur_els, self.deleted_keywords)
            if hit_del:
                return ("ALERT_DELETED", hit_del[0].label, list(cur_els))
            hit_abn = self._find_contains(cur_els, self.abnormal_keywords)
            if hit_abn:
                return ("ALERT_ABNORMAL", hit_abn[0].label, list(cur_els))
            if self._find_contains(cur_els, self.transfer_page_keywords) is not None:
                return ("TRANSFER_PAGE", "", list(cur_els))
            return None

        state, text, page_els = self._wait_for_condition("转账页面或提示弹窗", wait_transfer_or_alert)
        if state == "ALERT_DELETED":
            self._dismiss_alert_dialog(page_els)
            return (CheckStatus.DELETED, f"进入转账时弹出单删提示: {text}"), []
        if state == "ALERT_ABNORMAL":
            self._dismiss_alert_dialog(page_els)
            return (CheckStatus.ABNORMAL, f"进入转账时弹出异常提示: {text}"), []
        return None, page_els

    def _locate_keypad_point(self, elements: Sequence[UIElement], ch: str) -> Optional[Tuple[int, int]]:
        keypad_min_y = int(self._cap_h() * 0.45)
        key_el = self._find_exact(elements, [ch], min_y=keypad_min_y, prefer_clickable=True)
        if key_el is not None:
            return key_el.bounds.center

        # OCR 模式下小数点 "." 较小，若未单独识别出 "."，利用微信数字键盘几何位置推导（与 0 同行、与 3/6/9 同列）
        if ch == ".":
            zero_el = self._find_exact(elements, ["0"], min_y=keypad_min_y)
            col3_el = (
                self._find_exact(elements, ["9"], min_y=keypad_min_y)
                or self._find_exact(elements, ["6"], min_y=keypad_min_y)
                or self._find_exact(elements, ["3"], min_y=keypad_min_y)
            )
            if zero_el is not None and col3_el is not None:
                return col3_el.bounds.center[0], zero_el.bounds.center[1]
        return None

    def _input_transfer_amount_and_submit(self, transfer_elements: Optional[Sequence[UIElement]] = None) -> None:
        """在微信转账页面输入配置金额并点击「转账」按钮（绝不触碰密码输入，复用已解析元素避免重复 OCR）。"""
        if transfer_elements is not None:
            elements = list(transfer_elements)
        else:
            snap = self._capture()
            if snap.is_secure_or_black:
                raise NavigationError("尚未输入金额但已处于受保护界面，中止操作以确保安全")
            elements = snap.elements

        if self._find_contains(elements, self.password_keywords) is not None:
            raise NavigationError("尚未输入金额但已处于支付密码界面，中止操作以确保安全")

        # 1. 输入金额：在 OCR 模式下直接用 `adb input text` 一次输入最快且已实测稳定；XML 模式优先自定义键盘
        used_keypad = False
        if self.adb.active_backend == "uiautomator":
            keypad_points: List[Tuple[int, int]] = []
            can_use_keypad = True
            for ch in self.transfer_amount:
                pt = self._locate_keypad_point(elements, ch)
                if pt is None:
                    can_use_keypad = False
                    break
                keypad_points.append(pt)
            if can_use_keypad and keypad_points:
                used_keypad = True
                for ch, (kx, ky) in zip(self.transfer_amount, keypad_points):
                    tx, ty = self.adb.map_capture_point(kx, ky)
                    self.adb.tap(tx, ty)
                    time.sleep(0.18)

        if not used_keypad:
            edit_nodes = [
                el
                for el in elements
                if ("EditText" in el.class_name or el.text in ("¥", "￥"))
                and el.bounds.center[1] < int(self._cap_h() * 0.55)
            ]
            if edit_nodes:
                cx, cy = edit_nodes[0].bounds.center
                tx, ty = self.adb.map_capture_point(cx + int(self._cap_w() * 0.12), cy)
                self.adb.tap(tx, ty)
                time.sleep(0.25)
            self.adb.input_text(self.transfer_amount)
            time.sleep(0.30)

        # 2. 直接从当前转账页元素复用「转账」确认按钮坐标（仅未命中时再补做一次下半屏 OCR）
        ch = self._cap_h()
        submit_btn = self._find_exact(
            elements,
            [self.transfer_entry_text],
            min_y=int(ch * 0.45),
            prefer_clickable=True,
        ) or self._find_exact(
            elements,
            [self.transfer_entry_text],
            min_y=int(ch * 0.22),
            prefer_clickable=True,
        )
        if submit_btn is None:
            fresh = self._dump(crop_y_ratio=(0.45, 0.98))
            submit_btn = self._find_exact(
                fresh,
                [self.transfer_entry_text],
                min_y=int(self._cap_h() * 0.45),
                prefer_clickable=True,
            )
        if submit_btn is None:
            raise StepTimeoutError("在转账页面未找到可点击的「转账」确认按钮")

        self.logger.debug("点击确认「转账」按钮 at %s", submit_btn.bounds.center)
        self._tap_element(submit_btn, delay=0.65)

    def _wait_and_judge_transfer_result(self) -> Tuple[CheckStatus, str]:
        """
        等待点击「转账」后的反馈结果并判定：
        1. 优先检查是否出现「非好友」/单删提示 -> 已被单删；
        2. 其次检查关系异常/拉黑/账号受限提示 -> 关系异常；
        3. 再检查是否进入输入支付密码步骤（明文提示或 FLAG_SECURE 防截屏弹窗） -> 未被删除，并立即取消转账。
        """
        deadline = time.monotonic() + self.result_wait_timeout
        last_seen_texts: List[str] = []

        while time.monotonic() < deadline:
            if self._stop_requested:
                raise KeyboardInterrupt("用户请求中断")

            snap = self._capture()
            elements = snap.elements
            last_seen_texts = [el.label for el in elements if el.label][:20]

            # 若检测期间有微信语音/视频来电打断，暂停等待来电结束并续期超时时间
            if self._wait_if_incoming_call(elements):
                deadline = time.monotonic() + self.result_wait_timeout
                continue

            # OCR 模式下：如果点击确认转账后瞬间出现 FLAG_SECURE / 截屏黑屏，确认亮屏且前台仍在微信后立即判定为到达密码页并取消
            if snap.is_secure_or_black:
                awake = self.adb.is_screen_awake()
                is_sec, focus = self.adb.has_secure_window_in_focus()
                if awake and (is_sec or self.wechat_package in focus):
                    win_desc = "支付安全窗口" if ("UIPageFragmentActivity" in focus or is_sec) else "微信受保护窗口"
                    evidence = (
                        f"已到达受保护的支付密码界面（{win_desc}，{snap.capture_note or 'FLAG_SECURE'}，focus={focus}），已立即取消转账"
                    )
                    self._dismiss_password_modal_safely(initial_snapshot=snap)
                    return CheckStatus.NORMAL, evidence

            # 判定 1：单删提示（最高优先级，自动拼接弹窗内跨行完整文本）
            hit_deleted = self._find_contains(elements, self.deleted_keywords)
            if hit_deleted is not None:
                el, kw = hit_deleted
                full_msg = self._collect_dialog_multiline_text(elements, el)
                evidence = f"命中关键词「{kw}」，完整提示: {full_msg}"
                self._dismiss_alert_dialog(elements)
                return CheckStatus.DELETED, evidence

            # 判定 2：关系异常 / 拉黑 / 风险提示
            hit_abnormal = self._find_contains(elements, self.abnormal_keywords)
            if hit_abnormal is not None:
                el, kw = hit_abnormal
                full_msg = self._collect_dialog_multiline_text(elements, el)
                evidence = f"命中异常关键词「{kw}」，完整提示: {full_msg}"
                self._dismiss_alert_dialog(elements)
                return CheckStatus.ABNORMAL, evidence

            # 判定 3：进入输入支付密码步骤 -> 未被删除，立即安全取消！
            hit_password = self._find_contains(elements, self.password_keywords)
            if hit_password is not None:
                el, kw = hit_password
                evidence = f"已到达输入密码步骤（命中「{kw}」，文本: {el.label}），已立即取消转账"
                self._dismiss_password_modal_safely(initial_snapshot=snap)
                return CheckStatus.NORMAL, evidence

            time.sleep(self.poll_interval)

        raise StepTimeoutError(
            f"点击转账后在 {self.result_wait_timeout:.1f}s 内未识别到密码输入或非好友提示。当前可见文本摘要: {last_seen_texts[:8]}"
        )

    def _check_single_friend_once(self, display_name: str, row_element: UIElement) -> Tuple[FriendIdentity, CheckStatus, str]:
        # 点进好友主页后稍等 profile_load_delay（默认 1.2s），等朋友圈缩略图异步加载完成后再识别「发消息」按钮坐标，防止按钮下移点错
        self._tap_element(row_element, delay=self.profile_load_delay)

        def is_profile_ready(els: Sequence[UIElement]) -> Optional[Tuple[str, List[UIElement]]]:
            if self._find_exact(els, [self.send_message_text]) is not None:
                return ("PROFILE", list(els))
            if self._find_contains(els, ["微信号", "WeChat ID", "添加到通讯录", "音视频通话", "备注和标签"]) is not None:
                return ("PROFILE", list(els))
            # 防护：若意外进入非好友详情页的系统操作页（如标签、群聊、公众号列表），立即快速跳过
            if self._find_contains(els, ["未设置标签的朋友", "朋友权限", "发起群聊", "搜索公众号", "添加朋友"]) is not None:
                return ("NOT_PROFILE", list(els))
            return None

        page_kind, profile_elements = self._wait_for_condition(f"好友「{display_name}」详情页", is_profile_ready)
        if page_kind == "NOT_PROFILE":
            return FriendIdentity(display_name=display_name), CheckStatus.SKIPPED, "点击后进入的并非好友详情页（疑似系统操作行）"
        identity = self._extract_profile_identity(display_name, profile_elements)

        if identity.unique_key in self.store.processed_keys:
            return identity, CheckStatus.SKIPPED, "断点中已存在该好友记录，跳过重复检测"

        send_msg_btn = self._find_exact(profile_elements, [self.send_message_text])
        if send_msg_btn is None:
            return identity, CheckStatus.SKIPPED, "详情页无「发消息」按钮（可能为本人或特殊账号）"

        self._tap_element(send_msg_btn, delay=0.55)

        early_result, transfer_elements = self._open_transfer_from_chat()
        if early_result is not None:
            status, evidence = early_result
            return identity, status, evidence

        self._input_transfer_amount_and_submit(transfer_elements=transfer_elements)

        status, evidence = self._wait_and_judge_transfer_result()
        return identity, status, evidence

    def check_friend_with_retry(self, display_name: str, initial_row_el: UIElement) -> Tuple[CheckRecord, Optional[List[UIElement]]]:
        total_attempts = 1 + max(0, self.max_retries)
        last_error = ""
        final_identity = FriendIdentity(display_name=display_name)
        latest_contacts_els: Optional[List[UIElement]] = None

        for attempt in range(1, total_attempts + 1):
            try:
                self.logger.info("开始检测好友 [%s]（第 %d/%d 次尝试）", display_name, attempt, total_attempts)
                row_el = initial_row_el
                if attempt > 1:
                    elements = latest_contacts_els if latest_contacts_els is not None else self._dump()
                    visible, _ = self._extract_visible_contacts(elements)
                    matched = [el for name, el in visible if name == display_name]
                    if not matched:
                        raise NavigationError(f"重试时在通讯录当前页未重新定位到好友「{display_name}」")
                    row_el = matched[0]

                identity, status, evidence = self._check_single_friend_once(display_name, row_el)
                final_identity = identity

                latest_contacts_els = self.recover_to_contacts()

                record = CheckRecord(
                    friend_id=identity.friend_id,
                    display_name=identity.display_name,
                    wechat_id=identity.wechat_id,
                    status=status.value,
                    evidence=evidence,
                    checked_at=now_str(),
                    attempts=attempt,
                    error_detail="",
                )
                self.logger.info(
                    "检测完成 -> 好友: %s | 状态: %s | 依据: %s",
                    record.friend_id,
                    record.status,
                    record.evidence,
                )
                return record, latest_contacts_els

            except KeyboardInterrupt:
                raise
            except Exception as exc:
                last_error = f"{type(exc).__name__}: {exc}"
                self.logger.warning(
                    "检测好友 [%s] 第 %d/%d 次失败: %s",
                    display_name,
                    attempt,
                    total_attempts,
                    last_error,
                )
                if self.save_debug_xml_on_error and self._last_snapshot is not None:
                    saved = self.store.save_debug_snapshot(f"err_{display_name}_try{attempt}", self._last_snapshot)
                    if saved:
                        self.logger.info("已保存错误现场快照: %s", saved)

                try:
                    self.adb.check_connection(wechat_package=self.wechat_package, wake_screen=False)
                    latest_contacts_els = self.recover_to_contacts()
                except Exception as rec_exc:
                    self.logger.error("异常恢复阶段失败: %s", rec_exc)
                    latest_contacts_els = None

                if attempt < total_attempts:
                    self.logger.info("等待 %.1fs 后重试好友 [%s]...", self.retry_delay, display_name)
                    time.sleep(self.retry_delay)

        record = CheckRecord(
            friend_id=final_identity.friend_id,
            display_name=final_identity.display_name,
            wechat_id=final_identity.wechat_id,
            status=CheckStatus.ERROR.value,
            evidence=f"连续 {total_attempts} 次检测均失败",
            checked_at=now_str(),
            attempts=total_attempts,
            error_detail=last_error,
        )
        self.logger.error("好友 [%s] 最终检测失败: %s", record.friend_id, last_error)
        return record, latest_contacts_els

    # ---------- 主遍历循环 ----------

    def run(self) -> None:
        self.logger.info(
            "启动微信单删好友检测 | 识别模式: %s | 转账金额: %s | 步骤超时: %.1fs | 最大重试: %d | 上限人数: %s",
            self.adb.requested_backend,
            self.transfer_amount,
            self.step_timeout,
            self.max_retries,
            self.max_friends if self.max_friends > 0 else "不限",
        )
        if float(self.transfer_amount) > 1.0:
            self.logger.warning("当前配置的测试转账金额较高 (%s 元)，虽然脚本不会输入密码，仍建议设为 0.01。", self.transfer_amount)

        cached_contacts_els: Optional[List[UIElement]] = self.recover_to_contacts()
        if self.scroll_to_top_on_start:
            self.scroll_contacts_to_top()
            cached_contacts_els = None

        checked_this_run = 0
        unchanged_scroll_count = 0
        previous_page_signature: Tuple[str, ...] = ()

        for page_idx in range(1, self.max_scroll_pages + 1):
            if self._stop_requested:
                self.logger.info("收到停止信号，准备保存结果并退出...")
                break

            elements = cached_contacts_els if cached_contacts_els is not None else self._dump()
            cached_contacts_els = None
            if not self._is_on_contacts_tab(elements):
                elements = self.recover_to_contacts()

            visible_contacts, reached_bottom = self._extract_visible_contacts(elements)
            page_signature = tuple(name for name, _ in visible_contacts)
            self.logger.info(
                "通讯录第 %d 页扫描（后端=%s）: 可见候选好友 %d 人，是否见到底部统计=%s",
                page_idx,
                self.adb.active_backend,
                len(visible_contacts),
                reached_bottom,
            )

            current_visible_map: Dict[str, UIElement] = {name: el for name, el in visible_contacts}

            for display_name, _ in visible_contacts:
                if self._stop_requested:
                    break
                if self.max_friends > 0 and checked_this_run >= self.max_friends:
                    self.logger.info("已达到本次最大检测人数限制 (%d)，停止遍历。", self.max_friends)
                    return

                if display_name in self.store.processed_display_names:
                    self.logger.debug("好友 [%s] 已检测过，跳过。", display_name)
                    continue

                # 优先复用刚恢复回通讯录时的坐标，省去一次全屏重复 OCR
                if cached_contacts_els is not None:
                    fresh_visible, _ = self._extract_visible_contacts(cached_contacts_els)
                    current_visible_map = {name: el for name, el in fresh_visible}
                    cached_contacts_els = None

                row_el = current_visible_map.get(display_name)
                if row_el is None:
                    continue

                record, cached_contacts_els = self.check_friend_with_retry(display_name, row_el)
                identity = FriendIdentity(display_name=record.display_name, wechat_id=record.wechat_id)

                if not (record.status == CheckStatus.SKIPPED.value and "断点中已存在" in record.evidence):
                    self.store.add_record(identity, record)
                    checked_this_run += 1
                else:
                    self.store.processed_display_names.add(display_name)

                if not self._stop_requested and (self.max_friends == 0 or checked_this_run < self.max_friends):
                    pause = random.uniform(self.delay_min, self.delay_max)
                    time.sleep(pause)

            if self._stop_requested:
                break

            if reached_bottom:
                self.logger.info("已扫描至通讯录底部，全部好友检测完毕。")
                break

            if page_signature and page_signature == previous_page_signature:
                unchanged_scroll_count += 1
                if unchanged_scroll_count >= 2:
                    self.logger.info("连续 2 次滑动后通讯录内容无变化，判定已到达底部。")
                    break
            else:
                unchanged_scroll_count = 0
                previous_page_signature = page_signature

            # 使用按屏幕尺寸等比例的慢速短距离拖动，避免不同机型触发惯性飞滑跳过好友
            self.adb.swipe_ratio(
                0.5,
                self.scroll_start_y_ratio,
                0.5,
                self.scroll_end_y_ratio,
                duration_ms=self.scroll_duration_ms,
            )
            time.sleep(0.55)
            cached_contacts_els = None


# ========================== 日志与配置加载 ==========================


def setup_logging(log_file: str, verbose: bool = False) -> logging.Logger:
    log_path = Path(log_file)
    log_path.parent.mkdir(parents=True, exist_ok=True)

    logger = logging.getLogger("wechat_checker")
    logger.setLevel(logging.DEBUG)
    logger.handlers.clear()

    fmt = logging.Formatter("%(asctime)s [%(levelname)s] %(message)s", datefmt="%Y-%m-%d %H:%M:%S")

    file_handler = logging.FileHandler(log_path, encoding="utf-8")
    file_handler.setLevel(logging.DEBUG)
    file_handler.setFormatter(fmt)

    console_handler = logging.StreamHandler(sys.stdout)
    console_handler.setLevel(logging.DEBUG if verbose else logging.INFO)
    console_handler.setFormatter(fmt)

    logger.addHandler(file_handler)
    logger.addHandler(console_handler)
    return logger


def load_config(config_path: str) -> Dict[str, Any]:
    path = Path(config_path)
    if not path.exists():
        raise FileNotFoundError(f"配置文件不存在: {path.resolve()}")
    return json.loads(path.read_text(encoding="utf-8"))


def apply_cli_overrides(cfg: Dict[str, Any], args: argparse.Namespace) -> Dict[str, Any]:
    if args.device is not None:
        cfg["adb"]["device_serial"] = args.device
    if args.adb_path is not None:
        cfg["adb"]["adb_path"] = args.adb_path
    if args.backend is not None:
        cfg["adb"]["ui_backend"] = args.backend
    if args.amount is not None:
        cfg["transfer"]["amount"] = args.amount
    if args.timeout is not None:
        cfg["transfer"]["step_timeout_sec"] = args.timeout
        cfg["transfer"]["result_wait_timeout_sec"] = args.timeout
    if args.retries is not None:
        cfg["retry"]["max_retries"] = args.retries
    if args.max_friends is not None:
        cfg["detection"]["max_friends"] = args.max_friends
    if args.no_resume:
        cfg["detection"]["resume_from_checkpoint"] = False
    if args.no_scroll_top:
        cfg["detection"]["scroll_to_top_on_start"] = False

    if args.output_dir is not None:
        out = Path(args.output_dir)
        cfg["paths"]["output_dir"] = str(out)
        cfg["paths"]["deleted_list_file"] = str(out / "deleted_friends.txt")
        cfg["paths"]["results_csv_file"] = str(out / "check_results.csv")
        cfg["paths"]["results_json_file"] = str(out / "check_results.json")
        cfg["paths"]["log_file"] = str(out / "wechat_checker.log")
        cfg["paths"]["checkpoint_file"] = str(out / "checkpoint.json")
        cfg["paths"]["debug_xml_dir"] = str(out / "debug_xml")

    if args.deleted_file is not None:
        cfg["paths"]["deleted_list_file"] = args.deleted_file
    if args.log_file is not None:
        cfg["paths"]["log_file"] = args.log_file
    if args.csv_file is not None:
        cfg["paths"]["results_csv_file"] = args.csv_file
    return cfg


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="通过 ADB 操作安卓手机检测微信单删好友（转账至密码页即取消，绝不输入密码）"
    )
    parser.add_argument("-c", "--config", default="config.json", help="配置文件路径（默认: config.json）")
    parser.add_argument("--adb-path", default=None, help="ADB 可执行文件路径（默认读取配置）")
    parser.add_argument("-s", "--device", default=None, help="指定 ADB 设备序列号（多设备时必填）")
    parser.add_argument(
        "--backend",
        choices=["auto", "ocr", "uiautomator"],
        default=None,
        help="界面元素识别后端：auto（默认，自动回退 OCR）/ ocr / uiautomator",
    )
    parser.add_argument("--amount", default=None, help="测试转账金额，如 0.01（默认读取配置）")
    parser.add_argument("--timeout", type=float, default=None, help="操作与结果等待超时时间（秒）")
    parser.add_argument("--retries", type=int, default=None, help="单个好友检测异常时的最大重试次数")
    parser.add_argument("--output-dir", default=None, help="统一指定结果输出目录")
    parser.add_argument("--deleted-file", default=None, help="被单删好友名单保存路径")
    parser.add_argument("--csv-file", default=None, help="完整检测结果 CSV 保存路径")
    parser.add_argument("--log-file", default=None, help="完整运行日志保存路径")
    parser.add_argument("--max-friends", type=int, default=None, help="本次最多检测好友数量（0 为不限，适合先设 3~5 试跑）")
    parser.add_argument("--no-resume", action="store_true", help="忽略历史断点，重新开始检测")
    parser.add_argument("--no-scroll-top", action="store_true", help="启动时不自动滑回通讯录顶部，从当前位置开始")
    parser.add_argument("--check-adb", action="store_true", help="仅检查 ADB 连接并测试识别当前屏幕，不执行好友检测")
    parser.add_argument("-v", "--verbose", action="store_true", help="控制台输出详细 DEBUG 日志")
    return parser


def main() -> int:
    parser = build_arg_parser()
    args = parser.parse_args()

    try:
        cfg = load_config(args.config)
        cfg = apply_cli_overrides(cfg, args)
        validate_transfer_amount(cfg["transfer"]["amount"])
    except Exception as exc:
        print(f"[配置错误] {exc}", file=sys.stderr)
        return 2

    logger = setup_logging(cfg["paths"]["log_file"], verbose=args.verbose)
    logger.info("=" * 60)
    logger.info("微信单删好友检测脚本启动")

    adb = ADBClient(
        adb_path=cfg["adb"]["adb_path"],
        device_serial=cfg["adb"].get("device_serial", ""),
        command_timeout_sec=cfg["adb"].get("command_timeout_sec", 15),
        remote_dump_path=cfg["adb"].get("uiautomator_dump_remote_path", "/sdcard/wechat_checker_ui.xml"),
        ui_backend=cfg["adb"].get("ui_backend", "auto"),
        ocr_scale_width=cfg["adb"].get("ocr_scale_width", 800),
        ocr_min_score=cfg["adb"].get("ocr_min_score", 0.55),
        logger=logger,
    )

    try:
        device_info = adb.check_connection(
            wechat_package=cfg["ui"].get("wechat_package", "com.tencent.mm"),
            wake_screen=cfg["adb"].get("wake_screen_on_start", True),
        )
    except ADBError as exc:
        logger.error("ADB 连接检查失败: %s", exc)
        return 1

    store = ResultStore(cfg["paths"], device_info=device_info, config_snapshot=cfg)

    if args.check_adb:
        logger.info("执行 --check-adb 联调模式：测试获取当前屏幕 UI 结构...")
        try:
            focus = adb.get_current_focus()
            logger.info("当前手机前台窗口: %s", focus or "未知")
            snap = adb.dump_screen()
            saved = store.save_debug_snapshot("check_adb_screen", snap)
            logger.info(
                "屏幕识别成功！实际使用后端=%s，识别有效元素 %d 个，已导出快照至: %s",
                snap.backend,
                len(snap.elements),
                saved,
            )
            sample_texts = [e.label for e in snap.elements if e.label][:15]
            logger.info("当前屏幕部分文本预览: %s", sample_texts)
            return 0
        except Exception as exc:
            logger.error("获取 UI 结构失败: %s", exc)
            return 1

    if cfg["detection"].get("resume_from_checkpoint", True):
        store.load_checkpoint(logger)

    checker = WeChatFriendChecker(cfg, adb=adb, store=store, logger=logger)

    def handle_signal(signum, _frame):
        logger.warning("收到中断信号 (%s)，将在当前安全节点保存结果并退出...", signum)
        checker.request_stop()

    signal.signal(signal.SIGINT, handle_signal)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, handle_signal)

    try:
        checker.run()
    except KeyboardInterrupt:
        logger.warning("用户主动中断执行，正在保存已完成的检测结果...")
    except Exception as exc:
        logger.exception("程序运行出现未捕获异常: %s", exc)
        return 1
    finally:
        store.flush()
        summary = store.summary_counts()
        logger.info("-" * 60)
        logger.info("检测汇总: %s", json.dumps(summary, ensure_ascii=False))
        logger.info("被单删好友名单: %s", store.deleted_list_path.resolve())
        logger.info("完整结果 CSV : %s", store.results_csv_path.resolve())
        logger.info("完整结果 JSON: %s", store.results_json_path.resolve())
        logger.info("完整运行日志 : %s", Path(cfg["paths"]["log_file"]).resolve())
        logger.info("=" * 60)

    return 0


if __name__ == "__main__":
    sys.exit(main())
