#!/usr/bin/env python3
"""目录 HTTP · Windows 桌面小部件。

外观和 Android 版 1×1 桌面小部件一致：顶部标题、每个配置一行“名称:文件数”、
底部计时器显示距上次刷新过了多久。窗口贴在桌面层，按 Win+D 显示桌面时仍可见。
"""

from __future__ import annotations

import ctypes
import json
import logging
import os
import re
import sys
import time
import uuid
from ctypes import wintypes
from dataclasses import dataclass
from datetime import datetime
from logging.handlers import RotatingFileHandler
from pathlib import Path
from urllib.parse import urlsplit

from PyQt6.QtCore import (
    QEvent,
    QObject,
    QPoint,
    QPointF,
    QRect,
    QRectF,
    QProcess,
    QSettings,
    Qt,
    QTimer,
    QUrl,
    pyqtSignal,
)
from PyQt6.QtGui import (
    QAction,
    QBrush,
    QColor,
    QCursor,
    QFont,
    QFontMetrics,
    QIcon,
    QLinearGradient,
    QPainter,
    QPainterPath,
    QPen,
    QPixmap,
)
from PyQt6.QtNetwork import QNetworkAccessManager, QNetworkReply, QNetworkRequest
from PyQt6.QtWidgets import (
    QApplication,
    QDialog,
    QFrame,
    QGraphicsDropShadowEffect,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMenu,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QSizePolicy,
    QSystemTrayIcon,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

logger = logging.getLogger("DirHTTPWidget")

# ---------------------------------------------------------------------------
# 常量与数据
# ---------------------------------------------------------------------------

APP_NAME = "目录 HTTP"
WIDGET_TITLE = "文件夹文件数"
BASE_DIR = Path(__file__).resolve().parent
CONFIG_PATH = BASE_DIR / "config.json"
SETTINGS_PATH = BASE_DIR / "settings.ini"
LOG_PATH = BASE_DIR / "app.log"
ICON_PATH = BASE_DIR / "icon.ico"

CARD_WIDTH = 252
SHADOW_MARGIN = 16
ROW_HEIGHT = 18
ZOOM_MIN = 0.7
ZOOM_MAX = 2.5
ZOOM_STEP = 0.1
ZOOM_GUTTER = 8  # 卡片右侧额外留出的空间，用来放悬浮的 +/− 按钮
MIN_WINDOW_WIDTH = 170
MIN_WINDOW_HEIGHT = 120
RESIZE_EDGE = 7
AUTO_REFRESH_MS = 60 * 1000  # 每 1 分钟自动刷新
CHRONO_TICK_MS = 1000
FETCH_TIMEOUT_SECONDS = 5.0
MAX_RESPONSE_BYTES = 256 * 1024
COUNT_KEYS = ("fileCount", "count", "totalFileCount")
COUNT_LINE_RE = re.compile(r"^.*[:：]\s*(-?\d+)\s*$")

NAME_COLOR = "#1565C0"
VALUE_COLOR = "#D32F2F"

# 与 Android 版默认配置保持一致；首次运行时写入 config.json。
DEFAULT_CONFIGS = [
    ("s20u", "http://192.168.2.8:8080/api/roots/47d444f7ea43"),
    ("s20u", "http://192.168.2.130:8080/api/roots/47d444f7ea43"),
    ("s22u", "http://192.168.2.135:8081/api/roots/47d444f7ea43"),
    ("三", "http://192.168.2.94:8081/api/roots/47d444f7ea43"),
]


@dataclass
class ConfigRow:
    id: str
    name: str
    api_url: str


def new_row_id() -> str:
    return uuid.uuid4().hex[:12]


def default_rows() -> list[ConfigRow]:
    return [
        ConfigRow(f"default-{index + 1}", name, url)
        for index, (name, url) in enumerate(DEFAULT_CONFIGS)
    ]


class ConfigStore:
    """读写应用目录下的 config.json。写入使用临时文件 + 替换，避免半截文件。"""

    def __init__(self, path: Path = CONFIG_PATH) -> None:
        self.path = path

    def load(self) -> list[ConfigRow]:
        if not self.path.exists():
            rows = default_rows()
            try:
                self.save(rows)
            except OSError:
                logger.warning("无法创建默认配置文件 %s", self.path, exc_info=True)
            return rows

        try:
            payload = json.loads(self.path.read_text(encoding="utf-8"))
            items = payload.get("configs") if isinstance(payload, dict) else payload
            if not isinstance(items, list):
                raise ValueError("configs 必须是数组")

            rows: list[ConfigRow] = []
            used_ids: set[str] = set()
            for item in items:
                if not isinstance(item, dict):
                    continue
                name = str(item.get("name") or "").strip()
                api_url = str(item.get("apiUrl") or item.get("api_url") or "").strip()
                if not name or not api_url:
                    continue
                row_id = str(item.get("id") or "").strip()
                if not row_id or row_id in used_ids:
                    row_id = new_row_id()
                used_ids.add(row_id)
                rows.append(ConfigRow(row_id, name[:80], api_url))
            return rows
        except Exception:
            logger.warning("读取配置失败，已备份并使用默认配置", exc_info=True)
            self._backup_broken_file()
            rows = default_rows()
            try:
                self.save(rows)
            except OSError:
                logger.warning("无法写入默认配置", exc_info=True)
            return rows

    def save(self, rows: list[ConfigRow]) -> None:
        payload = {
            "version": 1,
            "configs": [
                {"id": row.id, "name": row.name, "apiUrl": row.api_url}
                for row in rows
            ],
        }
        tmp_path = self.path.with_name(self.path.name + ".tmp")
        tmp_path.write_text(
            json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        os.replace(tmp_path, self.path)

    def _backup_broken_file(self) -> None:
        try:
            backup = self.path.with_name(
                f"{self.path.stem}.broken-{datetime.now():%Y%m%d-%H%M%S}{self.path.suffix}"
            )
            self.path.replace(backup)
            logger.warning("损坏的配置已备份到 %s", backup)
        except OSError:
            logger.debug("备份损坏配置失败", exc_info=True)


# ---------------------------------------------------------------------------
# 网络与计数解析
# ---------------------------------------------------------------------------


def normalize_api_url(raw: str) -> str | None:
    value = (raw or "").strip()
    if not value or any(ch.isspace() for ch in value):
        return None
    if "://" not in value:
        value = "http://" + value
    try:
        parsed = urlsplit(value)
        _ = parsed.port
    except ValueError:
        return None
    if parsed.scheme.lower() not in ("http", "https") or not parsed.hostname:
        return None
    return value


def _count_from_mapping(mapping: dict) -> int | None:
    for key in COUNT_KEYS:
        if key not in mapping or mapping[key] is None:
            continue
        value = mapping[key]
        if isinstance(value, bool):
            continue
        if isinstance(value, (int, float)):
            return int(value)
        if isinstance(value, str):
            try:
                return int(value.strip())
            except ValueError:
                return None
    return None


def count_from_json(data: object) -> int | None:
    if isinstance(data, dict):
        roots = data.get("roots")
        if isinstance(roots, list):
            total = 0
            found = False
            for item in roots:
                if not isinstance(item, dict):
                    continue
                count = _count_from_mapping(item)
                if count is not None:
                    total += count
                    found = True
            if found:
                return total
        return _count_from_mapping(data)

    if isinstance(data, list):
        total = 0
        found = False
        for item in data:
            if not isinstance(item, dict):
                continue
            count = _count_from_mapping(item)
            if count is not None:
                total += count
                found = True
        return total if found else None

    return None


def extract_count_from_body(body: str) -> int | None:
    """从接口响应里提取文件数。兼容 JSON、纯数字和“名称: 数量”文本。"""
    text = body.strip()
    if not text:
        return None

    if text[0] in "[{":
        try:
            parsed = json.loads(text)
        except (ValueError, TypeError):
            pass
        else:
            count = count_from_json(parsed)
            if count is not None:
                return count

    if re.fullmatch(r"[-+]?\d+", text):
        return int(text)

    total = 0
    found = False
    for line in text.splitlines():
        match = COUNT_LINE_RE.match(line.strip())
        if not match:
            continue
        try:
            total += int(match.group(1))
            found = True
        except ValueError:
            continue
    return total if found else None


# ---------------------------------------------------------------------------
# 图标
# ---------------------------------------------------------------------------


def _draw_icon_pixmap(size: int) -> QPixmap:
    pixmap = QPixmap(size, size)
    pixmap.fill(Qt.GlobalColor.transparent)
    painter = QPainter(pixmap)
    painter.setRenderHint(QPainter.RenderHint.Antialiasing, True)

    s = float(size)
    margin = max(1.0, s * 0.02)
    background = QPainterPath()
    background.addRoundedRect(
        margin, margin, s - margin * 2, s - margin * 2, s * 0.22, s * 0.22
    )
    gradient = QLinearGradient(0, 0, s, s)
    gradient.setColorAt(0.0, QColor("#129383"))
    gradient.setColorAt(1.0, QColor("#07544B"))
    painter.fillPath(background, QBrush(gradient))

    painter.setPen(Qt.PenStyle.NoPen)
    painter.setBrush(QColor(255, 255, 255, 242))
    tab = QRectF(s * 0.19, s * 0.27, s * 0.30, s * 0.16)
    body = QRectF(s * 0.18, s * 0.34, s * 0.64, s * 0.39)
    painter.drawRoundedRect(tab, s * 0.035, s * 0.035)
    painter.drawRoundedRect(body, s * 0.065, s * 0.065)

    painter.setPen(
        QPen(
            QColor("#07544B"),
            max(1.0, s * 0.052),
            Qt.PenStyle.SolidLine,
            Qt.PenCapStyle.RoundCap,
        )
    )
    line_x = s * 0.28
    for frac, end_x in ((0.445, 0.64), (0.54, 0.72), (0.635, 0.58)):
        painter.drawLine(
            QPointF(line_x, s * frac), QPointF(s * end_x, s * frac)
        )

    painter.end()
    return pixmap


def build_app_icon() -> QIcon:
    if ICON_PATH.exists():
        icon = QIcon(str(ICON_PATH))
        if not icon.isNull():
            return icon
    icon = QIcon()
    for size in (16, 20, 24, 32, 40, 48, 64, 96, 128, 256):
        icon.addPixmap(_draw_icon_pixmap(size))
    return icon


# ---------------------------------------------------------------------------
# 通用控件
# ---------------------------------------------------------------------------


class ElidedLabel(QLabel):
    """单行省略标签，完整内容保留在 tooltip 中。"""

    def __init__(self, text: str = "", parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self._full_text = ""
        self.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
        self.setMinimumWidth(0)
        self.set_full_text(text)

    def set_full_text(self, text: str) -> None:
        self._full_text = text
        self.setToolTip(text)
        self._update_elided_text()

    def resizeEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        super().resizeEvent(event)
        self._update_elided_text()

    def changeEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        super().changeEvent(event)
        if event.type() in (
            QEvent.Type.FontChange,
            QEvent.Type.StyleChange,
            QEvent.Type.Show,
        ):
            self._update_elided_text()

    def _update_elided_text(self) -> None:
        width = max(0, self.contentsRect().width())
        metrics = QFontMetrics(self.font())
        elided = metrics.elidedText(
            self._full_text, Qt.TextElideMode.ElideMiddle, width
        )
        if self.text() != elided:
            super().setText(elided)


# ---------------------------------------------------------------------------
# Windows 桌面层绑定
# ---------------------------------------------------------------------------


class DesktopAnchor:
    """把顶层窗口变成桌面小部件。

    让窗口归桌面图标窗口所有，并在旁边没有操作时把它放回 z 序底部。
    这样普通应用窗口会盖住它，而按 Win+D 显示桌面时它仍然留在桌面上。
    """

    GWL_HWNDPARENT = -8
    GW_OWNER = 4
    HWND_BOTTOM = 1
    SWP_NOSIZE = 0x0001
    SWP_NOMOVE = 0x0002
    SWP_NOACTIVATE = 0x0010
    SWP_NOOWNERZORDER = 0x0200
    SW_SHOWNOACTIVATE = 4

    def __init__(self, window: QWidget) -> None:
        self.window = window
        self._user32: ctypes.WinDLL | None = None
        self._host_hwnd: int | None = None
        self._host_warning_logged = False

        self._check_timer = QTimer(window)
        self._check_timer.setInterval(4000)
        self._check_timer.timeout.connect(self._check_attachment)

        if sys.platform == "win32":
            self._init_win32()

    def _init_win32(self) -> None:
        user32 = ctypes.WinDLL("user32", use_last_error=True)
        self._user32 = user32

        user32.FindWindowW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR]
        user32.FindWindowW.restype = wintypes.HWND
        user32.FindWindowExW.argtypes = [
            wintypes.HWND,
            wintypes.HWND,
            wintypes.LPCWSTR,
            wintypes.LPCWSTR,
        ]
        user32.FindWindowExW.restype = wintypes.HWND
        user32.GetWindow.argtypes = [wintypes.HWND, wintypes.UINT]
        user32.GetWindow.restype = wintypes.HWND
        user32.IsWindow.argtypes = [wintypes.HWND]
        user32.IsWindow.restype = wintypes.BOOL
        user32.IsWindowVisible.argtypes = [wintypes.HWND]
        user32.IsWindowVisible.restype = wintypes.BOOL
        user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
        user32.ShowWindow.restype = wintypes.BOOL
        user32.SetWindowPos.argtypes = [
            wintypes.HWND,
            wintypes.HWND,
            ctypes.c_int,
            ctypes.c_int,
            ctypes.c_int,
            ctypes.c_int,
            wintypes.UINT,
        ]
        user32.SetWindowPos.restype = wintypes.BOOL
        user32.GetForegroundWindow.argtypes = []
        user32.GetForegroundWindow.restype = wintypes.HWND
        user32.GetWindowThreadProcessId.argtypes = [
            wintypes.HWND,
            ctypes.POINTER(wintypes.DWORD),
        ]
        user32.GetWindowThreadProcessId.restype = wintypes.DWORD
        user32.GetClassNameW.argtypes = [
            wintypes.HWND,
            wintypes.LPWSTR,
            ctypes.c_int,
        ]
        user32.GetClassNameW.restype = ctypes.c_int

        set_owner = getattr(user32, "SetWindowLongPtrW", None)
        if set_owner is None:
            set_owner = user32.SetWindowLongW
            set_owner.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_long]
            set_owner.restype = ctypes.c_long
        else:
            set_owner.argtypes = [
                wintypes.HWND,
                ctypes.c_int,
                ctypes.c_ssize_t,
            ]
            set_owner.restype = ctypes.c_ssize_t
        self._set_owner = set_owner

    @property
    def available(self) -> bool:
        return self._user32 is not None

    def _host(self) -> int | None:
        if self._user32 is None:
            return None
        user32 = self._user32
        progman = user32.FindWindowW("Progman", None)
        if progman:
            defview = user32.FindWindowExW(
                progman, None, "SHELLDLL_DefView", None
            )
            if defview:
                return int(defview)

        worker = user32.FindWindowExW(None, None, "WorkerW", None)
        while worker:
            defview = user32.FindWindowExW(
                worker, None, "SHELLDLL_DefView", None
            )
            if defview:
                return int(defview)
            worker = user32.FindWindowExW(None, worker, "WorkerW", None)

        if progman:
            return int(progman)
        return None

    def attach(self) -> None:
        if self._user32 is None:
            return
        try:
            hwnd = int(self.window.winId())
        except (RuntimeError, TypeError):
            return
        if not hwnd:
            return

        host = self._host()
        if host is None:
            if not self._host_warning_logged:
                logger.warning("找不到 Windows 桌面窗口，暂时按普通窗口运行")
                self._host_warning_logged = True
            return

        owner = self._user32.GetWindow(hwnd, self.GW_OWNER)
        owner_value = int(owner) if owner else 0
        if owner_value != host:
            self._set_owner(hwnd, self.GWL_HWNDPARENT, host)
            self._host_hwnd = host
        elif self._host_hwnd is None:
            self._host_hwnd = host

        if not self._check_timer.isActive():
            self._check_timer.start()

    def detach_timers(self) -> None:
        self._check_timer.stop()

    def is_other_app_foreground(self) -> bool:
        """前景窗口是否属于其他程序（桌面本身不算）。"""
        if self._user32 is None:
            return False
        user32 = self._user32
        foreground = user32.GetForegroundWindow()
        if not foreground:
            return False

        pid = wintypes.DWORD()
        user32.GetWindowThreadProcessId(foreground, ctypes.byref(pid))
        if pid.value == os.getpid():
            return False

        name_buffer = ctypes.create_unicode_buffer(256)
        user32.GetClassNameW(foreground, name_buffer, 256)
        return name_buffer.value not in (
            "Progman",
            "WorkerW",
            "SHELLDLL_DefView",
            "SysListView32",
        )

    def send_to_bottom(self) -> None:
        if self._user32 is None or not self.window.isVisible():
            return
        try:
            hwnd = int(self.window.winId())
        except (RuntimeError, TypeError):
            return
        if not hwnd:
            return
        self._user32.SetWindowPos(
            hwnd,
            self.HWND_BOTTOM,
            0,
            0,
            0,
            0,
            self.SWP_NOMOVE
            | self.SWP_NOSIZE
            | self.SWP_NOACTIVATE
            | self.SWP_NOOWNERZORDER,
        )

    def _check_attachment(self) -> None:
        if self._user32 is None or not self.window.isVisible():
            return
        try:
            hwnd = int(self.window.winId())
        except (RuntimeError, TypeError):
            return
        if not hwnd:
            return

        host = self._host()
        if host is None:
            return
        owner = self._user32.GetWindow(hwnd, self.GW_OWNER)
        owner_value = int(owner) if owner else 0
        if (
            owner_value != host
            or self._host_hwnd is None
            or not self._user32.IsWindow(self._host_hwnd)
        ):
            self._set_owner(hwnd, self.GWL_HWNDPARENT, host)
            self._host_hwnd = host

        if not self._user32.IsWindowVisible(hwnd):
            self._user32.ShowWindow(hwnd, self.SW_SHOWNOACTIVATE)


# ---------------------------------------------------------------------------
# 配置编辑对话框
# ---------------------------------------------------------------------------


class ConfigDialog(QDialog):
    def __init__(
        self,
        parent: QWidget | None,
        row: ConfigRow | None = None,
        suggested_name: str = "",
        suggested_url: str = "",
    ) -> None:
        super().__init__(parent)
        self.is_edit = row is not None
        self.setWindowTitle("编辑配置" if self.is_edit else "添加配置")
        self.setModal(True)
        self.setFixedWidth(470)
        self.setObjectName("ConfigDialog")
        self.result_name = row.name if row else suggested_name
        self.result_url = row.api_url if row else suggested_url

        self._build_ui()
        self._fill_values()

    def _build_ui(self) -> None:
        layout = QVBoxLayout(self)
        layout.setContentsMargins(26, 24, 26, 22)
        layout.setSpacing(12)

        title = QLabel("编辑配置" if self.is_edit else "添加配置")
        title.setObjectName("DialogTitle")
        layout.addWidget(title)

        intro = QLabel("每个配置会按「名称: 文件数」在小部件里显示一行。")
        intro.setObjectName("DialogIntro")
        intro.setWordWrap(True)
        layout.addWidget(intro)
        layout.addSpacing(4)

        name_label = QLabel("名称")
        name_label.setObjectName("FieldLabel")
        layout.addWidget(name_label)
        self.name_edit = QLineEdit()
        self.name_edit.setPlaceholderText("例如：s20u")
        self.name_edit.setMaxLength(80)
        layout.addWidget(self.name_edit)

        url_label = QLabel("API 地址")
        url_label.setObjectName("FieldLabel")
        layout.addWidget(url_label)
        self.url_edit = QLineEdit()
        self.url_edit.setPlaceholderText(
            "http://192.168.2.130:8080/api/roots/47d444f7ea43"
        )
        self.url_edit.setMaxLength(2000)
        layout.addWidget(self.url_edit)

        helper = QLabel(
            "会读取接口中的 fileCount、count 或 totalFileCount。"
            "不显示 JSON 原文，也不会修改对方设备上的文件。"
        )
        helper.setObjectName("FieldHelper")
        helper.setWordWrap(True)
        layout.addWidget(helper)

        self.error_label = QLabel("")
        self.error_label.setObjectName("FieldError")
        self.error_label.setWordWrap(True)
        self.error_label.hide()
        layout.addWidget(self.error_label)

        layout.addSpacing(6)
        buttons = QHBoxLayout()
        buttons.setSpacing(10)
        buttons.addStretch(1)

        cancel_button = QPushButton("取消")
        cancel_button.setObjectName("SecondaryButton")
        cancel_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        cancel_button.clicked.connect(self.reject)

        save_button = QPushButton("保存")
        save_button.setObjectName("PrimaryButton")
        save_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        save_button.setDefault(True)
        save_button.clicked.connect(self._validate_and_accept)

        buttons.addWidget(cancel_button)
        buttons.addWidget(save_button)
        layout.addLayout(buttons)

        self.name_edit.textChanged.connect(self._clear_error)
        self.url_edit.textChanged.connect(self._clear_error)
        self.name_edit.returnPressed.connect(self._validate_and_accept)
        self.url_edit.returnPressed.connect(self._validate_and_accept)

    def _fill_values(self) -> None:
        self.name_edit.setText(self.result_name)
        self.url_edit.setText(self.result_url)
        if not self.result_name:
            self.name_edit.setFocus()
        elif not self.result_url:
            self.url_edit.setFocus()
        else:
            self.url_edit.setFocus()
            self.url_edit.selectAll()

    def _clear_error(self) -> None:
        if self.error_label.isVisible():
            self.error_label.hide()
            self.error_label.setText("")

    def _show_error(self, message: str, widget: QLineEdit) -> None:
        self.error_label.setText(message)
        self.error_label.show()
        widget.setFocus()

    def _validate_and_accept(self) -> None:
        name = self.name_edit.text().strip()
        if not name:
            self._show_error("请输入名称。", self.name_edit)
            return

        normalized_url = normalize_api_url(self.url_edit.text())
        if not normalized_url:
            self._show_error("请输入有效的 http 或 https 地址。", self.url_edit)
            return

        self.result_name = name[:80]
        self.result_url = normalized_url
        self.accept()


# ---------------------------------------------------------------------------
# 配置管理对话框
# ---------------------------------------------------------------------------


class ConfigManagerDialog(QDialog):
    def __init__(
        self,
        parent: QWidget | None,
        rows: list[ConfigRow],
        icon: QIcon,
    ) -> None:
        super().__init__(parent)
        self.rows = [
            ConfigRow(row.id, row.name, row.api_url) for row in rows
        ]
        self.setWindowTitle("配置桌面小部件")
        self.setWindowIcon(icon)
        self.setModal(True)
        self.setObjectName("ConfigManagerDialog")
        self.setFixedWidth(560)

        self._build_ui()
        self._rebuild_list()

    def _build_ui(self) -> None:
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 22, 24, 20)
        layout.setSpacing(12)

        title = QLabel("配置桌面小部件")
        title.setObjectName("DialogTitle")
        layout.addWidget(title)

        intro = QLabel(
            "每一行对应一个名称和计数 API 地址；"
            "保存后，小部件会用「名称: 文件数」显示每一行。"
        )
        intro.setObjectName("DialogIntro")
        intro.setWordWrap(True)
        layout.addWidget(intro)

        self.scroll = QScrollArea()
        self.scroll.setObjectName("ManagerScroll")
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QFrame.Shape.NoFrame)
        self.scroll.setHorizontalScrollBarPolicy(
            Qt.ScrollBarPolicy.ScrollBarAlwaysOff
        )
        self.scroll.setVerticalScrollBarPolicy(
            Qt.ScrollBarPolicy.ScrollBarAsNeeded
        )
        self.scroll.viewport().setAutoFillBackground(False)

        self.rows_host = QWidget()
        self.rows_host.setObjectName("ManagerRowsHost")
        self.rows_layout = QVBoxLayout(self.rows_host)
        self.rows_layout.setContentsMargins(0, 0, 4, 0)
        self.rows_layout.setSpacing(8)
        self.scroll.setWidget(self.rows_host)
        layout.addWidget(self.scroll)

        buttons = QHBoxLayout()
        buttons.setSpacing(10)

        add_button = QPushButton("＋  添加配置")
        add_button.setObjectName("GhostButton")
        add_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        add_button.clicked.connect(self._add_row)
        buttons.addWidget(add_button)
        buttons.addStretch(1)

        cancel_button = QPushButton("取消")
        cancel_button.setObjectName("SecondaryButton")
        cancel_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        cancel_button.clicked.connect(self.reject)
        buttons.addWidget(cancel_button)

        save_button = QPushButton("保存")
        save_button.setObjectName("PrimaryButton")
        save_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        save_button.setDefault(True)
        save_button.clicked.connect(self._validate_and_accept)
        buttons.addWidget(save_button)

        layout.addLayout(buttons)

    def _clear_list(self) -> None:
        while self.rows_layout.count():
            item = self.rows_layout.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.deleteLater()

    def _rebuild_list(self) -> None:
        self._clear_list()

        if not self.rows:
            empty = QLabel("还没有配置。点击左下角“添加配置”。")
            empty.setObjectName("ManagerEmpty")
            empty.setAlignment(Qt.AlignmentFlag.AlignCenter)
            empty.setMinimumHeight(76)
            self.rows_layout.addWidget(empty)
        else:
            for row in self.rows:
                self.rows_layout.addWidget(self._make_row_widget(row))

        self.rows_layout.addStretch(1)
        self.rows_layout.activate()
        self.rows_host.adjustSize()
        content_height = self.rows_layout.sizeHint().height()
        self.scroll.setFixedHeight(max(90, min(content_height, 336)))
        self.layout().activate()
        self.adjustSize()

    def _make_row_widget(self, row: ConfigRow) -> QWidget:
        frame = QFrame()
        frame.setObjectName("ManagerRow")
        layout = QHBoxLayout(frame)
        layout.setContentsMargins(12, 9, 8, 9)
        layout.setSpacing(10)

        text_column = QVBoxLayout()
        text_column.setContentsMargins(0, 0, 0, 0)
        text_column.setSpacing(2)

        name_label = ElidedLabel(row.name)
        name_label.setObjectName("ManagerName")
        text_column.addWidget(name_label)

        url_label = ElidedLabel(row.api_url)
        url_label.setObjectName("ManagerUrl")
        text_column.addWidget(url_label)
        layout.addLayout(text_column, 1)

        copy_button = QPushButton("复制")
        copy_button.setObjectName("RowActionButton")
        copy_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        copy_button.setToolTip("复制 API 地址")
        copy_button.clicked.connect(
            lambda: self._copy_url(row, copy_button)
        )
        layout.addWidget(copy_button)

        edit_button = QPushButton("编辑")
        edit_button.setObjectName("RowActionButton")
        edit_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        edit_button.clicked.connect(lambda: self._edit_row(row))
        layout.addWidget(edit_button)

        delete_button = QPushButton("删除")
        delete_button.setObjectName("RowDeleteButton")
        delete_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        delete_button.clicked.connect(lambda: self._delete_row(row))
        layout.addWidget(delete_button)

        return frame

    def _copy_url(self, row: ConfigRow, button: QPushButton) -> None:
        clipboard = QApplication.clipboard()
        if clipboard is None:
            return
        clipboard.setText(row.api_url)
        button.setText("已复制")
        button.setEnabled(False)

        def restore() -> None:
            try:
                button.setText("复制")
                button.setEnabled(True)
            except RuntimeError:
                pass

        QTimer.singleShot(1200, restore)

    def _add_row(self) -> None:
        existing_names = {row.name for row in self.rows}
        number = len(self.rows) + 1
        while f"配置 {number}" in existing_names:
            number += 1
        suggested_url = self.rows[-1].api_url if self.rows else ""
        dialog = ConfigDialog(
            self,
            suggested_name=f"配置 {number}",
            suggested_url=suggested_url,
        )
        if dialog.exec() != QDialog.DialogCode.Accepted:
            return
        self.rows.append(
            ConfigRow(new_row_id(), dialog.result_name, dialog.result_url)
        )
        self._rebuild_list()

    def _edit_row(self, row: ConfigRow) -> None:
        if row not in self.rows:
            return
        dialog = ConfigDialog(self, row=row)
        if dialog.exec() != QDialog.DialogCode.Accepted:
            return
        row.name = dialog.result_name
        row.api_url = dialog.result_url
        self._rebuild_list()

    def _delete_row(self, row: ConfigRow) -> None:
        if row not in self.rows:
            return
        box = QMessageBox(self)
        box.setIcon(QMessageBox.Icon.Question)
        box.setWindowTitle("删除配置")
        box.setText(f"确定删除「{row.name}」吗？")
        box.setInformativeText("这只会删除小部件中的一行，不会影响对方设备上的文件。")
        delete_button = box.addButton("删除", QMessageBox.ButtonRole.DestructiveRole)
        cancel_button = box.addButton("取消", QMessageBox.ButtonRole.RejectRole)
        box.setDefaultButton(cancel_button)
        box.exec()
        if box.clickedButton() is not delete_button:
            return

        self.rows = [item for item in self.rows if item is not row]
        self._rebuild_list()

    def _validate_and_accept(self) -> None:
        normalized_rows: list[ConfigRow] = []
        seen_ids: set[str] = set()
        for index, row in enumerate(self.rows, 1):
            name = row.name.strip()
            if not name:
                QMessageBox.warning(
                    self, "配置不完整", f"第 {index} 行还没有填写名称。"
                )
                return
            normalized_url = normalize_api_url(row.api_url)
            if not normalized_url:
                QMessageBox.warning(
                    self,
                    "配置不完整",
                    f"第 {index} 行的 API 地址无效。",
                )
                return
            row_id = row.id
            if not row_id or row_id in seen_ids:
                row_id = new_row_id()
            seen_ids.add(row_id)
            normalized_rows.append(
                ConfigRow(row_id, name[:80], normalized_url)
            )
        self.rows = normalized_rows
        self.accept()


# ---------------------------------------------------------------------------
# 桌面小部件
# ---------------------------------------------------------------------------


class WidgetCard(QFrame):
    context_menu_requested = pyqtSignal(QPoint)
    double_clicked = pyqtSignal()
    user_resized = pyqtSignal()

    def __init__(self, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.setObjectName("Card")
        self.setAttribute(Qt.WidgetAttribute.WA_Hover, True)
        self.setMouseTracking(True)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.setToolTip(
            "拖动移动 · 拖边框缩放 · 悬停后点 +/− 调字号 · "
            "双击配置 · 右键更多操作"
        )
        self.scroll_area: QScrollArea | None = None
        self.row_height = ROW_HEIGHT
        self._drag_offset: QPoint | None = None
        self._resize_edges: Qt.Edge | None = None
        self._resize_start_global: QPoint | None = None
        self._resize_start_geometry: QRect | None = None
        self._update_cursor(QPoint(-1, -1))

    def _edges_at(self, pos: QPoint) -> Qt.Edge | None:
        edges = Qt.Edge(0)
        if pos.x() <= RESIZE_EDGE:
            edges |= Qt.Edge.LeftEdge
        elif pos.x() >= self.width() - RESIZE_EDGE:
            edges |= Qt.Edge.RightEdge
        if pos.y() <= RESIZE_EDGE:
            edges |= Qt.Edge.TopEdge
        elif pos.y() >= self.height() - RESIZE_EDGE:
            edges |= Qt.Edge.BottomEdge
        return edges if edges else None

    def _update_cursor(self, pos: QPoint) -> None:
        edges = self._edges_at(pos) if pos.x() >= 0 else None
        if edges is None:
            shape = Qt.CursorShape.OpenHandCursor
        elif edges in (
            Qt.Edge.LeftEdge | Qt.Edge.TopEdge,
            Qt.Edge.RightEdge | Qt.Edge.BottomEdge,
        ):
            shape = Qt.CursorShape.SizeFDiagCursor
        elif edges in (
            Qt.Edge.RightEdge | Qt.Edge.TopEdge,
            Qt.Edge.LeftEdge | Qt.Edge.BottomEdge,
        ):
            shape = Qt.CursorShape.SizeBDiagCursor
        elif edges & (Qt.Edge.LeftEdge | Qt.Edge.RightEdge):
            shape = Qt.CursorShape.SizeHorCursor
        else:
            shape = Qt.CursorShape.SizeVerCursor
        self.setCursor(QCursor(shape))

    def mousePressEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        if event.button() == Qt.MouseButton.LeftButton:
            position = event.position().toPoint()
            edges = self._edges_at(position)
            if edges is not None:
                self._resize_edges = edges
                self._resize_start_global = event.globalPosition().toPoint()
                self._resize_start_geometry = self.window().geometry()
                event.accept()
                return
            self._drag_offset = (
                event.globalPosition().toPoint()
                - self.window().frameGeometry().topLeft()
            )
            self.setCursor(QCursor(Qt.CursorShape.ClosedHandCursor))
            event.accept()
            return
        super().mousePressEvent(event)

    def mouseMoveEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        if (
            self._resize_edges is not None
            and self._resize_start_global is not None
            and self._resize_start_geometry is not None
            and event.buttons() & Qt.MouseButton.LeftButton
        ):
            self._perform_resize(event.globalPosition().toPoint())
            event.accept()
            return
        if (
            self._drag_offset is not None
            and event.buttons() & Qt.MouseButton.LeftButton
        ):
            self.window().move(event.globalPosition().toPoint() - self._drag_offset)
            event.accept()
            return
        if not event.buttons():
            self._update_cursor(event.position().toPoint())
        super().mouseMoveEvent(event)

    def mouseReleaseEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        was_resizing = self._resize_edges is not None
        self._drag_offset = None
        self._resize_edges = None
        self._resize_start_global = None
        self._resize_start_geometry = None
        self._update_cursor(event.position().toPoint())
        if event.button() == Qt.MouseButton.LeftButton and was_resizing:
            self.user_resized.emit()
        super().mouseReleaseEvent(event)

    def mouseDoubleClickEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        if event.button() == Qt.MouseButton.LeftButton:
            if self._edges_at(event.position().toPoint()) is None:
                self.double_clicked.emit()
            event.accept()
            return
        super().mouseDoubleClickEvent(event)

    def wheelEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        if self.scroll_area is not None:
            bar = self.scroll_area.verticalScrollBar()
            if bar.maximum() > bar.minimum():
                steps = event.angleDelta().y() / 120.0
                bar.setValue(bar.value() - int(steps * self.row_height * 3))
                event.accept()
                return
        super().wheelEvent(event)

    def _perform_resize(self, global_pos: QPoint) -> None:
        if (
            self._resize_edges is None
            or self._resize_start_global is None
            or self._resize_start_geometry is None
        ):
            return

        start = self._resize_start_geometry
        dx = global_pos.x() - self._resize_start_global.x()
        dy = global_pos.y() - self._resize_start_global.y()
        min_width = self.window().minimumWidth()
        min_height = self.window().minimumHeight()

        x, y = start.x(), start.y()
        width, height = start.width(), start.height()
        right = start.x() + start.width()
        bottom = start.y() + start.height()

        if self._resize_edges & Qt.Edge.LeftEdge:
            x = min(start.x() + dx, right - min_width)
            width = right - x
        elif self._resize_edges & Qt.Edge.RightEdge:
            width = max(min_width, start.width() + dx)
        if self._resize_edges & Qt.Edge.TopEdge:
            y = min(start.y() + dy, bottom - min_height)
            height = bottom - y
        elif self._resize_edges & Qt.Edge.BottomEdge:
            height = max(min_height, start.height() + dy)

        self.window().setGeometry(x, y, width, height)

    def contextMenuEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        self.context_menu_requested.emit(event.globalPos())
        event.accept()


class CountLine(QWidget):
    """一行“名称:数量”。颜色、等宽字体与 Android 小部件一致。"""

    def __init__(
        self,
        row: ConfigRow,
        count: int | None,
        parent: QWidget | None = None,
        font_scale: float = 1.0,
    ) -> None:
        super().__init__(parent)
        self.row_data = row
        self._count = count
        self._font_scale = font_scale
        self._font = QFont("Consolas")
        self._apply_font()
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)

    @property
    def row_height(self) -> int:
        return max(12, round(ROW_HEIGHT * self._font_scale))

    def _apply_font(self) -> None:
        self._font.setPointSizeF(max(5.0, 9.0 * self._font_scale))
        self.setFont(self._font)
        self.setFixedHeight(self.row_height)

    def set_font_scale(self, scale: float) -> None:
        if abs(scale - self._font_scale) < 1e-6:
            return
        self._font_scale = scale
        self._apply_font()
        self.update()

    def set_count(self, count: int | None) -> None:
        if count != self._count:
            self._count = count
            self.update()

    def paintEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        painter = QPainter(self)
        painter.setRenderHint(QPainter.RenderHint.TextAntialiasing, True)
        painter.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        metrics = QFontMetrics(self._font)
        painter.setFont(self._font)

        name_text = f"{self.row_data.name}:"
        value_text = "-" if self._count is None else str(self._count)
        value_width = metrics.horizontalAdvance(value_text)
        available_name_width = max(
            0, self.width() - value_width - 6
        )
        name_text = metrics.elidedText(
            name_text, Qt.TextElideMode.ElideRight, available_name_width
        )

        name_width = metrics.horizontalAdvance(name_text)
        total_width = name_width + value_width
        x = max(0, (self.width() - total_width) // 2)
        baseline = (self.height() - metrics.height()) // 2 + metrics.ascent()

        painter.setPen(QColor(NAME_COLOR))
        painter.drawText(x, baseline, name_text)
        painter.setPen(QColor(VALUE_COLOR))
        painter.drawText(x + name_width, baseline, value_text)
        painter.end()


class DesktopWidget(QWidget):
    hidden_to_tray = pyqtSignal()
    restart_requested = pyqtSignal()

    def __init__(
        self,
        store: ConfigStore,
        app_icon: QIcon,
        settings: QSettings,
        parent: QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        self.store = store
        self.app_icon = app_icon
        self.settings = settings
        self.rows: list[ConfigRow] = []
        self._line_widgets: dict[str, CountLine] = {}
        self._counts: dict[str, int | None] = {}
        self._errors: dict[str, str] = {}
        self._generation = 0
        self._pending = 0
        self._refreshing = False
        self._last_refreshed_at: datetime | None = None
        self._allow_close = False
        self._hide_notice_shown = False
        self._on_desktop_layer = False
        self._desktop_hold_until = 0.0
        self._quitting = False
        self._custom_size = False
        self._font_scale = self._read_font_scale()
        self._zoom_visible = False
        self.empty_label: QLabel | None = None

        self._network = QNetworkAccessManager(self)
        self._replies: list[QNetworkReply] = []

        self.setObjectName("DesktopWidget")
        self.setWindowTitle(f"{APP_NAME} · 桌面小部件")
        self.setWindowIcon(app_icon)
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setWindowFlags(
            Qt.WindowType.Tool
            | Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowDoesNotAcceptFocus
        )
        self.setMinimumSize(MIN_WINDOW_WIDTH, MIN_WINDOW_HEIGHT)

        self._desktop_anchor = DesktopAnchor(self)
        self._desktop_settle_timer = QTimer(self)
        self._desktop_settle_timer.setInterval(500)
        self._desktop_settle_timer.timeout.connect(self._settle_to_desktop)

        self._auto_timer = QTimer(self)
        self._auto_timer.setSingleShot(True)
        self._auto_timer.timeout.connect(self._auto_refresh)

        self._chrono_timer = QTimer(self)
        self._chrono_timer.setInterval(CHRONO_TICK_MS)
        self._chrono_timer.timeout.connect(self._update_chronometer)

        self._position_timer = QTimer(self)
        self._position_timer.setSingleShot(True)
        self._position_timer.setInterval(350)
        self._position_timer.timeout.connect(self._persist_position)

        app = QApplication.instance()
        if app is not None:
            app.installEventFilter(self)

        self._build_ui()
        self.card.installEventFilter(self)
        self._layout_overlay_controls()
        self._apply_font_scale()
        self.rows = self.store.load()
        self._counts = {row.id: None for row in self.rows}
        self._rebuild_lines()
        self._restore_geometry()

    # -- 界面 -------------------------------------------------------------

    def _build_ui(self) -> None:
        outer = QVBoxLayout(self)
        outer.setContentsMargins(
            SHADOW_MARGIN,
            SHADOW_MARGIN,
            SHADOW_MARGIN + ZOOM_GUTTER,
            SHADOW_MARGIN,
        )
        outer.setSpacing(0)

        self.card = WidgetCard(self)
        outer.addWidget(self.card, 1)

        shadow = QGraphicsDropShadowEffect(self.card)
        shadow.setBlurRadius(22)
        shadow.setOffset(0, 5)
        shadow.setColor(QColor(55, 35, 20, 48))
        self.card.setGraphicsEffect(shadow)

        card_layout = QVBoxLayout(self.card)
        card_layout.setContentsMargins(12, 10, 12, 10)
        card_layout.setSpacing(0)

        header_row = QHBoxLayout()
        header_row.setContentsMargins(0, 0, 0, 0)
        header_row.setSpacing(0)

        self.header = QLabel(WIDGET_TITLE, self.card)
        self.header.setObjectName("WidgetHeader")
        self.header.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.header.setAttribute(
            Qt.WidgetAttribute.WA_TransparentForMouseEvents, True
        )
        header_row.addWidget(self.header, 1)

        # 缩放按钮和关闭按钮不占布局空间。关闭按钮浮在卡片右上角；
        # 缩放按钮是窗口右侧（卡片外）的一条竖排小面板，悬停时出现。
        self.zoom_box = QWidget(self)
        self.zoom_box.setObjectName("ZoomPanel")
        self.zoom_box.setAttribute(
            Qt.WidgetAttribute.WA_StyledBackground, True
        )
        self.zoom_box.setFixedSize(20, 40)
        zoom_layout = QVBoxLayout(self.zoom_box)
        zoom_layout.setContentsMargins(1, 1, 1, 1)
        zoom_layout.setSpacing(2)

        self.zoom_in_button = QToolButton(self.zoom_box)
        self.zoom_in_button.setObjectName("ZoomButton")
        self.zoom_in_button.setText("＋")
        self.zoom_in_button.setFixedSize(18, 18)
        self.zoom_in_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        self.zoom_in_button.clicked.connect(
            lambda: self._change_font_scale(ZOOM_STEP)
        )

        self.zoom_out_button = QToolButton(self.zoom_box)
        self.zoom_out_button.setObjectName("ZoomButton")
        self.zoom_out_button.setText("−")
        self.zoom_out_button.setFixedSize(18, 18)
        self.zoom_out_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        self.zoom_out_button.clicked.connect(
            lambda: self._change_font_scale(-ZOOM_STEP)
        )

        zoom_layout.addWidget(self.zoom_in_button)
        zoom_layout.addWidget(self.zoom_out_button)
        self.zoom_box.hide()

        self.close_button = QToolButton(self.card)
        self.close_button.setObjectName("CloseButton")
        self.close_button.setText("✕")
        self.close_button.setToolTip("关闭小部件（程序继续留在托盘）")
        self.close_button.setCursor(QCursor(Qt.CursorShape.PointingHandCursor))
        self.close_button.setFixedSize(16, 16)
        self.close_button.clicked.connect(self.hide_dashboard)

        card_layout.addLayout(header_row)
        card_layout.addSpacing(5)

        self.rows_scroll = QScrollArea(self.card)
        self.rows_scroll.setObjectName("RowsScroll")
        self.rows_scroll.setWidgetResizable(True)
        self.rows_scroll.setFrameShape(QFrame.Shape.NoFrame)
        self.rows_scroll.setHorizontalScrollBarPolicy(
            Qt.ScrollBarPolicy.ScrollBarAlwaysOff
        )
        self.rows_scroll.setVerticalScrollBarPolicy(
            Qt.ScrollBarPolicy.ScrollBarAlwaysOff
        )
        self.rows_scroll.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.rows_scroll.setAttribute(
            Qt.WidgetAttribute.WA_TransparentForMouseEvents, True
        )
        self.rows_scroll.viewport().setAutoFillBackground(False)

        self.rows_host = QWidget()
        self.rows_host.setObjectName("RowsHost")
        self.rows_host.setAttribute(
            Qt.WidgetAttribute.WA_TransparentForMouseEvents, True
        )
        self.rows_layout = QVBoxLayout(self.rows_host)
        self.rows_layout.setContentsMargins(0, 0, 0, 0)
        self.rows_layout.setSpacing(0)
        self.rows_scroll.setWidget(self.rows_host)
        card_layout.addWidget(self.rows_scroll, 1)
        self.card.scroll_area = self.rows_scroll

        card_layout.addSpacing(4)
        self.chronometer = QLabel("00:00", self.card)
        self.chronometer.setObjectName("ChronoLabel")
        self.chronometer.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.chronometer.setFixedHeight(16)
        self.chronometer.setAttribute(
            Qt.WidgetAttribute.WA_TransparentForMouseEvents, True
        )
        card_layout.addWidget(self.chronometer)

        self.card.context_menu_requested.connect(self._show_context_menu)
        self.card.double_clicked.connect(self.open_config_manager)
        self.card.user_resized.connect(self._on_user_resized)

        # 用定时器检查光标是否在卡片内，避免鼠标移到子控件上时
        # 父控件的 leaveEvent 导致按钮闪烁。
        self._hover_timer = QTimer(self)
        self._hover_timer.setInterval(120)
        self._hover_timer.timeout.connect(self._update_hover_state)

    def _layout_overlay_controls(self) -> None:
        if not hasattr(self, "close_button"):
            return
        card = self.card
        self.close_button.move(max(12, card.width() - 12 - 16), 10)
        self.close_button.raise_()

        # +/− 面板贴着卡片右侧、垂直居中，位于卡片外的窗口边距里。
        card_geom = card.geometry()
        self.zoom_box.move(
            card_geom.x() + card_geom.width() + 2,
            card_geom.y() + (card_geom.height() - self.zoom_box.height()) // 2,
        )
        self.zoom_box.raise_()

    def _update_hover_state(self) -> None:
        if not self.isVisible():
            return
        global_pos = QCursor.pos()
        # 卡片右侧多算 10px，方便从卡片移到 +/− 面板上时保持显示。
        inside = self.card.rect().adjusted(0, 0, 10, 0).contains(
            self.card.mapFromGlobal(global_pos)
        )
        if not inside and self.zoom_box.isVisible():
            inside = self.zoom_box.rect().contains(
                self.zoom_box.mapFromGlobal(global_pos)
            )
        if inside == self._zoom_visible:
            return
        self._zoom_visible = inside
        self.zoom_box.setVisible(inside)
        if inside:
            self.zoom_box.raise_()
            self._update_zoom_buttons_state()

    def _read_font_scale(self) -> float:
        value = self.settings.value("font/scale", None)
        try:
            scale = float(value)
        except (TypeError, ValueError):
            return 1.0
        return min(ZOOM_MAX, max(ZOOM_MIN, scale))

    def _update_zoom_buttons_state(self) -> None:
        self.zoom_out_button.setEnabled(self._font_scale > ZOOM_MIN + 1e-6)
        self.zoom_in_button.setEnabled(self._font_scale < ZOOM_MAX - 1e-6)
        percent = round(self._font_scale * 100)
        self.zoom_out_button.setToolTip(f"缩小字体（当前 {percent}%）")
        self.zoom_in_button.setToolTip(f"放大字体（当前 {percent}%）")

    def _change_font_scale(self, delta: float) -> None:
        new_scale = round(
            min(ZOOM_MAX, max(ZOOM_MIN, self._font_scale + delta)), 2
        )
        if abs(new_scale - self._font_scale) < 1e-6:
            return
        self._font_scale = new_scale
        try:
            self.settings.setValue("font/scale", new_scale)
            self.settings.sync()
        except (TypeError, OSError):
            logger.debug("保存字号失败", exc_info=True)
        self._apply_font_scale()
        if not self._custom_size:
            self._apply_natural_size()
        else:
            required = self._required_window_width()
            if self.width() < required:
                self.resize(required, self.height())

    def _apply_font_scale(self) -> None:
        scale = self._font_scale
        self.header.setStyleSheet(f"font-size: {10.5 * scale:.1f}pt;")
        self.chronometer.setStyleSheet(f"font-size: {9.0 * scale:.1f}pt;")
        self.chronometer.setFixedHeight(max(12, round(16 * scale)))
        self.card.row_height = max(12, round(ROW_HEIGHT * scale))
        for line in self._line_widgets.values():
            line.set_font_scale(scale)
        if self.empty_label is not None:
            self.empty_label.setStyleSheet(
                f"font-size: {9.0 * scale:.1f}pt;"
            )
            self.empty_label.setFixedHeight(self.card.row_height)
        self._update_zoom_buttons_state()

    def _clear_lines(self) -> None:
        while self.rows_layout.count():
            item = self.rows_layout.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.deleteLater()

    def _display_rows(self) -> list[ConfigRow]:
        """与 Android 小部件一致：同名配置相邻，保留第一次出现的顺序。"""
        grouped: dict[str, list[ConfigRow]] = {}
        for row in self.rows:
            grouped.setdefault(row.name, []).append(row)
        return [row for group in grouped.values() for row in group]

    def _rebuild_lines(self) -> None:
        self._generation += 1
        self._pending = 0
        self._refreshing = False
        self._abort_replies()
        self._clear_lines()
        self._line_widgets.clear()

        display_rows = self._display_rows()
        self.rows_layout.addStretch(1)
        self.empty_label = None
        if not display_rows:
            empty = QLabel("还没有配置", self.rows_host)
            empty.setObjectName("EmptyLine")
            empty.setAlignment(Qt.AlignmentFlag.AlignCenter)
            empty.setStyleSheet(
                f"font-size: {9.0 * self._font_scale:.1f}pt;"
            )
            empty.setFixedHeight(self.card.row_height)
            empty.setAttribute(
                Qt.WidgetAttribute.WA_TransparentForMouseEvents, True
            )
            self.empty_label = empty
            self.rows_layout.addWidget(empty)
        else:
            for row in display_rows:
                line = CountLine(
                    row,
                    self._counts.get(row.id),
                    self.rows_host,
                    font_scale=self._font_scale,
                )
                self._line_widgets[row.id] = line
                self.rows_layout.addWidget(line)
        self.rows_layout.addStretch(1)

        self._update_chronometer()
        if not self._custom_size:
            self._apply_natural_size()

    def _title_width(self) -> int:
        title_font = QFont("Microsoft YaHei UI")
        title_font.setPointSizeF(10.5 * self._font_scale)
        title_font.setWeight(QFont.Weight.Bold)
        return QFontMetrics(title_font).horizontalAdvance(WIDGET_TITLE)

    def _required_window_width(self) -> int:
        # +128：左右各 64px，给右上角的缩放/关闭按钮留出空间，
        # 字号放大后标题既不会被裁掉，也不会被悬浮按钮遮住。
        card_width = max(CARD_WIDTH, self._title_width() + 128)
        return card_width + SHADOW_MARGIN * 2 + ZOOM_GUTTER

    def _natural_window_size(self) -> tuple[int, int]:
        display_count = max(1, len(self._display_rows()))
        scale = self._font_scale
        row_h = max(12, round(ROW_HEIGHT * scale))
        header_h = max(16, round(20 * scale))
        chrono_h = max(12, round(16 * scale))
        # 32 外边距 + 20 卡片内边距 + 标题 + 9 间距 + 计时器
        height = 61 + header_h + display_count * row_h + chrono_h
        width = self._required_window_width()
        screen = QApplication.primaryScreen()
        if screen is not None:
            area = screen.availableGeometry()
            width = min(width, max(MIN_WINDOW_WIDTH, area.width() - 40))
            height = min(height, max(MIN_WINDOW_HEIGHT, area.height() - 60))
        return width, height

    def _apply_natural_size(self) -> None:
        width, height = self._natural_window_size()
        if self.width() != width or self.height() != height:
            self.resize(width, height)

    def _on_user_resized(self) -> None:
        self._custom_size = True
        self._persist_position()

    def _update_chronometer(self) -> None:
        if self._last_refreshed_at is None:
            seconds = 0
        else:
            seconds = int(
                (datetime.now() - self._last_refreshed_at).total_seconds()
            )
        self.chronometer.setText(self._format_elapsed(max(0, seconds)))

    @staticmethod
    def _format_elapsed(seconds: int) -> str:
        hours, remainder = divmod(seconds, 3600)
        minutes, secs = divmod(remainder, 60)
        if hours:
            return f"{hours}:{minutes:02d}:{secs:02d}"
        return f"{minutes:02d}:{secs:02d}"

    # -- 菜单与配置 -------------------------------------------------------

    def _show_context_menu(self, global_pos: QPoint) -> None:
        menu = QMenu(self)
        refresh_action = menu.addAction("刷新(&S)")
        config_action = menu.addAction("配置…")
        menu.addSeparator()
        restart_action = menu.addAction("重启(&R)")
        hide_action = menu.addAction("隐藏到托盘")

        chosen = menu.exec(global_pos)
        if chosen is refresh_action:
            self.refresh_all()
        elif chosen is config_action:
            self.open_config_manager()
        elif chosen is restart_action:
            self.restart_requested.emit()
        elif chosen is hide_action:
            self.hide_dashboard()

    def open_config_manager(self) -> None:
        if not self.isVisible():
            self.show_dashboard()
        dialog = ConfigManagerDialog(self, self.rows, self.app_icon)
        if dialog.exec() != QDialog.DialogCode.Accepted:
            return

        new_rows = dialog.rows
        old_signature = [
            (row.id, row.name, row.api_url) for row in self.rows
        ]
        new_signature = [
            (row.id, row.name, row.api_url) for row in new_rows
        ]
        if new_signature == old_signature:
            return
        self._apply_rows(new_rows)

    def _apply_rows(self, new_rows: list[ConfigRow]) -> None:
        old_by_id = {row.id: row for row in self.rows}
        new_counts: dict[str, int | None] = {}
        new_errors: dict[str, str] = {}
        for row in new_rows:
            old = old_by_id.get(row.id)
            if old is not None and old.api_url == row.api_url:
                new_counts[row.id] = self._counts.get(row.id)
                if row.id in self._errors:
                    new_errors[row.id] = self._errors[row.id]
            else:
                new_counts[row.id] = None

        self.rows = new_rows
        self._counts = new_counts
        self._errors = new_errors

        try:
            self.store.save(self.rows)
        except OSError as exc:
            logger.error("保存配置失败", exc_info=True)
            QMessageBox.warning(
                self,
                "无法保存配置",
                f"配置已更新，但写入 config.json 失败：\n\n{exc}\n\n"
                "请检查文件夹权限后重试。",
            )

        self._rebuild_lines()
        if self.rows:
            self.refresh_all()
        else:
            self._last_refreshed_at = None
            self._auto_timer.stop()
            self._update_chronometer()

    # -- 刷新 -------------------------------------------------------------

    def refresh_all(self) -> None:
        if not self.rows:
            self._refreshing = False
            self._auto_timer.stop()
            self._last_refreshed_at = None
            self._update_chronometer()
            return
        if self._refreshing:
            return

        self._auto_timer.stop()
        self._generation += 1
        generation = self._generation
        self._abort_replies()
        self._refreshing = True
        self._pending = len(self.rows)

        for row in self.rows:
            self._request_count(generation, row)

    def _request_count(self, generation: int, row: ConfigRow) -> None:
        request = QNetworkRequest(QUrl(row.api_url))
        request.setTransferTimeout(int(FETCH_TIMEOUT_SECONDS * 1000))
        request.setHeader(
            QNetworkRequest.KnownHeaders.UserAgentHeader,
            "DirHTTP-DesktopWidget/1.0",
        )
        request.setRawHeader(
            b"Accept", b"application/json, text/plain;q=0.9, */*;q=0.7"
        )

        reply = self._network.get(request)
        reply.setProperty("dirhttpTooLarge", False)
        reply.downloadProgress.connect(
            lambda received, _total, r=reply: self._guard_reply_size(
                r, received
            )
        )
        reply.finished.connect(
            lambda g=generation, row_id=row.id, r=reply: self._on_reply_finished(
                g, row_id, r
            )
        )
        self._replies.append(reply)

    def _guard_reply_size(self, reply: QNetworkReply, received: int) -> None:
        if received <= MAX_RESPONSE_BYTES:
            return
        try:
            if not reply.property("dirhttpTooLarge"):
                reply.setProperty("dirhttpTooLarge", True)
                reply.abort()
        except RuntimeError:
            pass

    def _remove_reply(self, reply: QNetworkReply) -> None:
        try:
            self._replies.remove(reply)
        except ValueError:
            pass

    def _abort_replies(self) -> None:
        replies, self._replies = self._replies, []
        for reply in replies:
            try:
                reply.finished.disconnect()
                reply.downloadProgress.disconnect()
            except (TypeError, RuntimeError):
                pass
            try:
                reply.abort()
            except RuntimeError:
                pass
            reply.deleteLater()

    def _reply_charset(self, reply: QNetworkReply) -> str:
        content_type = reply.header(
            QNetworkRequest.KnownHeaders.ContentTypeHeader
        )
        if content_type:
            match = re.search(
                r"charset\s*=\s*\"?([^\s;\"]+)",
                str(content_type),
                re.IGNORECASE,
            )
            if match:
                return match.group(1)
        return "utf-8"

    def _on_reply_finished(
        self, generation: int, row_id: str, reply: QNetworkReply
    ) -> None:
        self._remove_reply(reply)
        if generation != self._generation:
            reply.deleteLater()
            return

        count: int | None = None
        error = ""
        try:
            status = reply.attribute(
                QNetworkRequest.Attribute.HttpStatusCodeAttribute
            )
            if reply.property("dirhttpTooLarge"):
                error = "响应内容过大"
            elif isinstance(status, int) and status >= 400:
                error = f"HTTP {status}"
            elif reply.error() != QNetworkReply.NetworkError.NoError:
                error = self._network_error_text(reply, status)
            else:
                raw = bytes(reply.readAll())
                if len(raw) > MAX_RESPONSE_BYTES:
                    error = "响应内容过大"
                else:
                    try:
                        text = raw.decode(
                            self._reply_charset(reply), errors="replace"
                        )
                    except LookupError:
                        text = raw.decode("utf-8", errors="replace")
                    count = extract_count_from_body(text)
                    if count is None:
                        error = "响应中没有可识别的文件数量"
        except Exception:
            logger.warning("处理接口响应失败", exc_info=True)
            error = "处理响应失败"
        finally:
            reply.deleteLater()

        if generation != self._generation:
            return
        if row_id not in self._line_widgets:
            return

        line = self._line_widgets.get(row_id)
        if error:
            logger.debug("%s 读取失败：%s", row_id, error)
            self._errors[row_id] = error
            # 读取失败（超时、无法连接、无有效数量等）时显示 "-"，不保留旧值。
            self._counts[row_id] = None
            if line is not None:
                line.set_count(None)
        else:
            logger.debug("%s 读取成功：%s", row_id, count)
            self._counts[row_id] = count
            self._errors.pop(row_id, None)
            if line is not None:
                line.set_count(count)

        self._pending = max(0, self._pending - 1)
        if self._pending == 0:
            self._finish_refresh()

    def _finish_refresh(self) -> None:
        self._refreshing = False
        self._last_refreshed_at = datetime.now()
        self._update_chronometer()
        if self.isVisible():
            self._auto_timer.start(AUTO_REFRESH_MS)

    def _network_error_text(self, reply: QNetworkReply, status: object) -> str:
        error = reply.error()
        if error in (
            QNetworkReply.NetworkError.TimeoutError,
            QNetworkReply.NetworkError.OperationCanceledError,
        ):
            return "连接超时"
        if error == QNetworkReply.NetworkError.ConnectionRefusedError:
            return "无法连接：目标计算机积极拒绝"
        if error == QNetworkReply.NetworkError.HostNotFoundError:
            return "无法解析主机名"
        if isinstance(status, int) and status >= 400:
            return f"HTTP {status}"
        reason = reply.errorString().strip()
        return f"网络错误：{reason}" if reason else "网络错误"

    # -- 自动刷新 ---------------------------------------------------------

    def _refresh_if_stale(self) -> None:
        if not self.isVisible():
            return
        if self._last_refreshed_at is None:
            self.refresh_all()
            return
        elapsed_ms = int(
            (datetime.now() - self._last_refreshed_at).total_seconds() * 1000
        )
        remaining = AUTO_REFRESH_MS - elapsed_ms
        if remaining <= 0:
            self.refresh_all()
        elif not self._auto_timer.isActive():
            self._auto_timer.start(max(1000, remaining))

    def _auto_refresh(self) -> None:
        if not self.isVisible():
            return
        self.refresh_all()

    # -- 桌面层与窗口生命周期 --------------------------------------------

    def show_dashboard(self) -> None:
        self._desktop_hold_until = time.monotonic() + 5.0
        self._on_desktop_layer = False
        self.show()
        # show 完成后再设置 owner，否则 Qt 会把 owner 清掉。
        self._desktop_anchor.attach()
        self.raise_()

    def hide_dashboard(self) -> None:
        self._persist_position()
        self.hide()
        self.hidden_to_tray.emit()

    def _settle_to_desktop(self) -> None:
        if (
            not self.isVisible()
            or self._on_desktop_layer
            or time.monotonic() < self._desktop_hold_until
        ):
            return
        if self._desktop_anchor.is_other_app_foreground():
            self._desktop_anchor.send_to_bottom()
            self._on_desktop_layer = True

    def eventFilter(self, watched, event) -> bool:  # type: ignore[no-untyped-def]
        if watched is self.card and event.type() == QEvent.Type.Resize:
            self._layout_overlay_controls()
        if event.type() in (
            QEvent.Type.MouseButtonPress,
            QEvent.Type.KeyPress,
            QEvent.Type.Wheel,
        ):
            target = watched if isinstance(watched, QWidget) else None
            if target is not None:
                try:
                    if target is self or self.isAncestorOf(target):
                        self._desktop_hold_until = time.monotonic() + 6.0
                except RuntimeError:
                    pass
        return super().eventFilter(watched, event)

    def showEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        super().showEvent(event)
        if self._desktop_hold_until <= time.monotonic():
            self._desktop_hold_until = time.monotonic() + 3.0
        QTimer.singleShot(0, self._desktop_anchor.attach)
        self._desktop_settle_timer.start()
        self._chrono_timer.start()
        self._hover_timer.start()
        self._update_chronometer()
        QTimer.singleShot(0, self._layout_overlay_controls)
        QTimer.singleShot(0, self._refresh_if_stale)

    def hideEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        self._auto_timer.stop()
        self._chrono_timer.stop()
        self._desktop_settle_timer.stop()
        self._hover_timer.stop()
        self._zoom_visible = False
        self.zoom_box.hide()
        self._desktop_anchor.detach_timers()
        super().hideEvent(event)

    def closeEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        self._persist_position()
        if self._allow_close:
            event.accept()
            return
        event.ignore()
        self.hide_dashboard()

    def moveEvent(self, event) -> None:  # type: ignore[no-untyped-def]
        super().moveEvent(event)
        if hasattr(self, "_position_timer"):
            self._position_timer.start()

    def _persist_position(self) -> None:
        if self._position_timer.isActive():
            self._position_timer.stop()
        self.settings.setValue("window/x", self.x())
        self.settings.setValue("window/y", self.y())
        if self._custom_size:
            self.settings.setValue("window/w", self.width())
            self.settings.setValue("window/h", self.height())
        else:
            self.settings.remove("window/w")
            self.settings.remove("window/h")
        self.settings.sync()

    def _restore_geometry(self) -> None:
        saved_width = self._read_int("window/w")
        saved_height = self._read_int("window/h")
        if saved_width is not None and saved_height is not None:
            self._custom_size = True
            self.resize(
                max(MIN_WINDOW_WIDTH, saved_width),
                max(MIN_WINDOW_HEIGHT, saved_height),
            )
        else:
            self._custom_size = False
            self._apply_natural_size()

        x = self._read_int("window/x")
        y = self._read_int("window/y")
        if x is not None and y is not None:
            candidate = QRect(QPoint(x, y), self.size())
            for screen in QApplication.screens():
                overlap = screen.availableGeometry().intersected(candidate)
                if overlap.width() >= 40 and overlap.height() >= 40:
                    self.move(x, y)
                    return

        screen = QApplication.primaryScreen()
        if screen is None:
            return
        area = screen.availableGeometry()
        self.move(
            area.right() - self.width() - 20,
            area.top() + 24,
        )

    def _read_int(self, key: str) -> int | None:
        value = self.settings.value(key, None)
        if value is None:
            return None
        try:
            return int(value)
        except (TypeError, ValueError):
            return None

    def save_state(self) -> None:
        self._persist_position()

    def prepare_to_quit(self) -> None:
        if self._quitting:
            return
        self._quitting = True
        self._allow_close = True
        self._auto_timer.stop()
        self._chrono_timer.stop()
        self._desktop_settle_timer.stop()
        self._desktop_anchor.detach_timers()
        app = QApplication.instance()
        if app is not None:
            app.removeEventFilter(self)
        self._generation += 1
        self._pending = 0
        self._abort_replies()
        self._persist_position()
        self.close()


# ---------------------------------------------------------------------------
# 托盘
# ---------------------------------------------------------------------------


def launch_new_instance() -> bool:
    """用当前 Python 解释器和相同参数启动一个新的应用实例。"""
    program = sys.executable
    if not program:
        return False
    arguments = [str(Path(__file__).resolve()), *sys.argv[1:]]
    try:
        started, _pid = QProcess.startDetached(
            program, arguments, str(BASE_DIR)
        )
    except Exception:
        logger.exception("启动新实例失败")
        return False
    return bool(started)


class TrayController(QObject):
    def __init__(self, app: QApplication) -> None:
        super().__init__()
        self.app = app
        self.app_icon = build_app_icon()
        self.app.setWindowIcon(self.app_icon)
        self.settings = QSettings(str(SETTINGS_PATH), QSettings.Format.IniFormat)
        self.store = ConfigStore(CONFIG_PATH)
        self.window = DesktopWidget(self.store, self.app_icon, self.settings)
        self.window.hidden_to_tray.connect(self._on_hidden_to_tray)
        self.window.restart_requested.connect(self.restart)

        self.tray = QSystemTrayIcon(self.app_icon, self)
        self.tray.setToolTip(f"{APP_NAME} · 文件夹文件数")

        self.menu = QMenu()
        self.open_action = QAction("打开仪表盘(&Y)", self.menu)
        self.refresh_action = QAction("刷新数据(&S)", self.menu)
        self.config_action = QAction("配置…", self.menu)
        self.restart_action = QAction("重启(&R)", self.menu)
        self.quit_action = QAction("退出(&X)", self.menu)

        self.open_action.triggered.connect(self.show_dashboard)
        self.refresh_action.triggered.connect(self.refresh_dashboard)
        self.config_action.triggered.connect(self.open_config)
        self.restart_action.triggered.connect(self.restart)
        self.quit_action.triggered.connect(self.quit)

        self.menu.addAction(self.open_action)
        self.menu.addAction(self.refresh_action)
        self.menu.addAction(self.config_action)
        self.menu.addSeparator()
        self.menu.addAction(self.restart_action)
        self.menu.addAction(self.quit_action)
        self.menu.setDefaultAction(self.open_action)

        self.tray.setContextMenu(self.menu)
        self.tray.activated.connect(self._on_tray_activated)
        self.tray.show()

    def show_dashboard(self) -> None:
        self.window.show_dashboard()

    def refresh_dashboard(self) -> None:
        if not self.window.isVisible():
            self.window.show_dashboard()
        self.window.refresh_all()

    def open_config(self) -> None:
        if not self.window.isVisible():
            self.window.show_dashboard()
        self.window.open_config_manager()

    def _on_tray_activated(
        self, reason: QSystemTrayIcon.ActivationReason
    ) -> None:
        if reason in (
            QSystemTrayIcon.ActivationReason.Trigger,
            QSystemTrayIcon.ActivationReason.DoubleClick,
        ):
            self.show_dashboard()

    def _on_hidden_to_tray(self) -> None:
        if self._hide_notice_shown:
            return
        self._hide_notice_shown = True
        self.tray.showMessage(
            APP_NAME,
            "小部件已收起。单击托盘图标，或右键选择“打开仪表盘”即可重新显示。",
            QSystemTrayIcon.MessageIcon.Information,
            3500,
        )

    def start(self, start_hidden: bool) -> None:
        self._hide_notice_shown = False
        if start_hidden:
            QTimer.singleShot(
                700,
                lambda: self.tray.showMessage(
                    APP_NAME,
                    "程序已在系统托盘运行。单击图标打开桌面小部件。",
                    QSystemTrayIcon.MessageIcon.Information,
                    3000,
                ),
            )
        else:
            self.window.show_dashboard()

    def restart(self) -> None:
        self.window.save_state()
        if not launch_new_instance():
            QMessageBox.warning(
                self.window,
                "无法重启",
                "未能启动新的程序实例，请手动重新打开 app.py。",
            )
            return
        self.quit()

    def shutdown(self) -> None:
        self.window.prepare_to_quit()
        self.tray.hide()

    def quit(self) -> None:
        self.shutdown()
        self.app.quit()


# ---------------------------------------------------------------------------
# 样式
# ---------------------------------------------------------------------------

APP_STYLESHEET = """
QWidget {
    font-family: "Microsoft YaHei UI", "Segoe UI", sans-serif;
    color: #241F1B;
}
QWidget#DesktopWidget {
    background: transparent;
}
QFrame#Card {
    background: #FFFFFF;
    border: 1px solid #EAE3DC;
    border-radius: 16px;
}
QFrame#Card:hover {
    border-color: #DCCFC4;
}
QWidget#RowsHost {
    background: transparent;
}
QScrollArea#RowsScroll {
    background: transparent;
    border: none;
}
QScrollArea#RowsScroll > QWidget > QWidget {
    background: transparent;
}
QLabel#WidgetHeader {
    color: #E65100;
    font-size: 10.5pt;
    font-weight: 700;
}
QLabel#ChronoLabel {
    color: #D32F2F;
    font-family: "Consolas", "Cascadia Mono", monospace;
    font-size: 9pt;
}
QLabel#EmptyLine {
    color: #6F7975;
    font-size: 9pt;
}
QToolButton#CloseButton {
    background: transparent;
    border: none;
    border-radius: 5px;
    color: #B49A8A;
    font-size: 9pt;
    padding: 0;
}
QToolButton#CloseButton:hover {
    background: #FDECEA;
    color: #B3261E;
}
QWidget#ZoomPanel {
    background: rgba(255, 255, 255, 238);
    border: 1px solid #E3DAD2;
    border-radius: 10px;
}
QToolButton#ZoomButton {
    background: transparent;
    border: none;
    border-radius: 8px;
    color: #5E7B72;
    font-size: 10pt;
    padding: 0;
}
QToolButton#ZoomButton:hover {
    background: #E6F3EE;
    color: #0A574C;
}
QToolButton#ZoomButton:pressed {
    background: #D6EAE2;
}
QToolButton#ZoomButton:disabled {
    color: #CFD8D3;
}
QMenu {
    background: #FFFFFF;
    border: 1px solid #DFE5E1;
    padding: 5px;
}
QMenu::item {
    padding: 7px 26px 7px 22px;
    border-radius: 5px;
    color: #24332E;
    font-size: 9pt;
}
QMenu::item:selected {
    background: #EAF5F1;
    color: #0A574C;
}
QMenu::separator {
    height: 1px;
    background: #EBEFEC;
    margin: 4px 8px;
}
QToolTip {
    background: #16332C;
    color: #F4FBF8;
    border: 1px solid #2C5147;
    padding: 5px 7px;
    font-size: 8.5pt;
}
QDialog#ConfigDialog, QDialog#ConfigManagerDialog {
    background: #F9FBFA;
}
QLabel#DialogTitle {
    font-size: 14pt;
    font-weight: 700;
    color: #0B0B0B;
}
QLabel#DialogIntro {
    font-size: 9pt;
    color: #6E7C76;
}
QLabel#FieldLabel {
    font-size: 9pt;
    font-weight: 600;
    color: #293B35;
    margin-top: 3px;
}
QLabel#FieldHelper {
    font-size: 8pt;
    color: #898781;
}
QLabel#FieldError {
    font-size: 8.5pt;
    color: #B42318;
}
QDialog#ConfigDialog QLineEdit {
    background: #FFFFFF;
    border: 1px solid #DDE5E1;
    border-radius: 8px;
    padding: 8px 10px;
    font-size: 9.5pt;
    color: #0B0B0B;
    selection-background-color: #BDEDE1;
    selection-color: #073B33;
}
QDialog#ConfigDialog QLineEdit:focus {
    border-color: #4FAE9D;
}
QPushButton#PrimaryButton {
    background: #116B5E;
    border: none;
    border-radius: 8px;
    padding: 7px 18px;
    color: #FFFFFF;
    font-size: 9pt;
    font-weight: 600;
}
QPushButton#PrimaryButton:hover {
    background: #0C7C6C;
}
QPushButton#PrimaryButton:pressed {
    background: #09594F;
}
QPushButton#SecondaryButton {
    background: transparent;
    border: 1px solid #D9E2DD;
    border-radius: 8px;
    padding: 7px 16px;
    color: #4D5E58;
    font-size: 9pt;
}
QPushButton#SecondaryButton:hover {
    background: #EEF4F1;
}
QPushButton#GhostButton {
    background: transparent;
    border: 1px solid #DCE4DF;
    border-radius: 8px;
    padding: 6px 12px;
    color: #17685B;
    font-size: 9pt;
    font-weight: 600;
}
QPushButton#GhostButton:hover {
    background: #EDF7F3;
    border-color: #C6DCD4;
}
QPushButton#GhostButton:pressed {
    background: #E1F0EA;
}
QScrollArea#ManagerScroll {
    background: transparent;
    border: none;
}
QWidget#ManagerRowsHost {
    background: transparent;
}
QFrame#ManagerRow {
    background: #F6F8F5;
    border: 1px solid #EAECE7;
    border-radius: 10px;
}
QLabel#ManagerName {
    font-size: 10pt;
    font-weight: 600;
    color: #0B0B0B;
}
QLabel#ManagerUrl {
    font-family: "Cascadia Mono", "Consolas", "Courier New", monospace;
    font-size: 8.5pt;
    color: #60756D;
}
QLabel#ManagerEmpty {
    color: #6E7C76;
    font-size: 9pt;
}
QPushButton#RowActionButton, QPushButton#RowDeleteButton {
    background: transparent;
    border: none;
    border-radius: 6px;
    padding: 4px 8px;
    font-size: 8.5pt;
    color: #17685B;
}
QPushButton#RowActionButton:hover {
    background: #E6F0EC;
}
QPushButton#RowDeleteButton {
    color: #B3261E;
}
QPushButton#RowDeleteButton:hover {
    background: #FDECEA;
}
QScrollBar:vertical {
    background: transparent;
    width: 7px;
    margin: 2px 0;
}
QScrollBar::handle:vertical {
    background: #CBD9D3;
    min-height: 24px;
    border-radius: 3px;
}
QScrollBar::handle:vertical:hover {
    background: #AFC4BC;
}
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical {
    height: 0px;
}
QScrollBar::add-page:vertical, QScrollBar::sub-page:vertical {
    background: transparent;
}
QMessageBox {
    background: #F9FBFA;
}
QMessageBox QLabel {
    color: #16221E;
    font-size: 9pt;
}
QMessageBox QPushButton {
    min-width: 72px;
    padding: 6px 12px;
}
"""


# ---------------------------------------------------------------------------
# 入口
# ---------------------------------------------------------------------------


def configure_logging() -> None:
    logger.setLevel(logging.INFO)
    formatter = logging.Formatter(
        "%(asctime)s [%(levelname)s] %(message)s", "%Y-%m-%d %H:%M:%S"
    )
    try:
        handler = RotatingFileHandler(
            LOG_PATH,
            maxBytes=512 * 1024,
            backupCount=2,
            encoding="utf-8",
        )
        handler.setFormatter(formatter)
        logger.addHandler(handler)
    except OSError:
        pass


def handle_uncaught_exception(exc_type, exc_value, exc_traceback) -> None:
    if issubclass(exc_type, KeyboardInterrupt):
        sys.__excepthook__(exc_type, exc_value, exc_traceback)
        return
    logger.critical(
        "未捕获的异常",
        exc_info=(exc_type, exc_value, exc_traceback),
    )


def main() -> int:
    configure_logging()
    sys.excepthook = handle_uncaught_exception

    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)
    app.setStyle("Fusion")
    app.setApplicationName("DirHTTPWidget")
    app.setApplicationDisplayName(APP_NAME)
    app.setOrganizationName("DirHTTP")
    app.setStyleSheet(APP_STYLESHEET)

    if not QSystemTrayIcon.isSystemTrayAvailable():
        QMessageBox.critical(
            None,
            APP_NAME,
            "当前系统托盘不可用，程序无法常驻运行。",
        )
        return 1

    controller = TrayController(app)
    app.aboutToQuit.connect(controller.shutdown)
    start_hidden = "--hidden" in sys.argv[1:]
    controller.start(start_hidden=start_hidden)
    logger.info("桌面小部件已启动（hidden=%s）", start_hidden)
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
