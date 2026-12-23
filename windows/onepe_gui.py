# language: Python 3.9+, file: onepe_gui.py, target: Windows 10/11 & Linux (PySide6 + pynput)
# *Apple-design fluid UI: spring-animated segmented tabs, glass cards, live skin heads + per-player mute*
from __future__ import annotations

import asyncio
import math
import os
import sys
import threading
import time
import uuid
from typing import Any, Optional

import sounddevice as sd
from PySide6.QtCore import QPoint, QRectF, Qt, QTimer, Signal, QObject
from PySide6.QtGui import QColor, QFont, QPainter, QPainterPath, QPen, QPixmap
from PySide6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QDialog,
    QDialogButtonBox,
    QFrame,
    QGraphicsDropShadowEffect,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QSlider,
    QStackedWidget,
    QVBoxLayout,
    QWidget,
)

import onepe_voice as ov

# Apple-inspired dark vibrancy palette
BG_CANVAS = "#0A0C10"
BG_CARD = "#131722"
BG_ELEV = "#1B2130"
BG_INPUT = "#0E121B"
BORDER_SUBTLE = "rgba(255, 255, 255, 0.08)"
BORDER_BRIGHT = "rgba(255, 255, 255, 0.16)"
ACCENT_BLUE = "#0A84FF"
ACCENT_GREEN = "#30D158"
ACCENT_AMBER = "#FF9F0A"
ACCENT_RED = "#FF453A"
ACCENT_CYAN = "#64D2FF"
TEXT_PRIMARY = "#F5F7FA"
TEXT_SECONDARY = "#98A2B3"
TEXT_MUTED = "#667085"

DEFAULT_BINDS: dict[str, str] = {
    "toggle_mute": "m",
    "toggle_deafen": "",
    "toggle_whisper": "",
    "ptt": "v",
    "toggle_overlay": "",
}

BIND_LABELS: list[tuple[str, str]] = [
    ("toggle_mute", "Микрофон (Вкл/Выкл)"),
    ("toggle_deafen", "Звук / Deafen (Вкл/Выкл)"),
    ("toggle_whisper", "Шёпот (Вкл/Выкл)"),
    ("ptt", "Push-to-Talk (удерживать)"),
    ("toggle_overlay", "Мини-оверлей (Показать/Скрыть)"),
]

QSS = f"""
QWidget {{
    background-color: {BG_CANVAS};
    color: {TEXT_PRIMARY};
    font-family: -apple-system, "SF Pro Text", "Segoe UI", "Inter", sans-serif;
    font-size: 13px;
}}
QFrame#glassCard {{
    background-color: {BG_CARD};
    border: 1px solid {BORDER_SUBTLE};
    border-top-color: {BORDER_BRIGHT};
    border-radius: 16px;
}}
QFrame#playerRow {{
    background-color: {BG_CARD};
    border: 1px solid {BORDER_SUBTLE};
    border-radius: 13px;
}}
QFrame#playerRowSpeaking {{
    background-color: #13211B;
    border: 1px solid rgba(48, 209, 88, 0.45);
    border-radius: 13px;
}}
QFrame#pill {{
    background-color: rgba(18, 22, 32, 232);
    border: 1px solid rgba(255, 255, 255, 0.16);
    border-radius: 20px;
}}
QFrame#muteBanner {{
    background-color: rgba(255, 69, 58, 0.14);
    border: 1px solid rgba(255, 69, 58, 0.45);
    border-radius: 12px;
}}
QPushButton {{
    background-color: {BG_ELEV};
    color: {TEXT_PRIMARY};
    border: 1px solid {BORDER_SUBTLE};
    border-top-color: {BORDER_BRIGHT};
    border-radius: 11px;
    padding: 8px 14px;
    font-weight: 600;
}}
QPushButton:hover {{
    background-color: #232A3C;
    border-color: rgba(255, 255, 255, 0.22);
}}
QPushButton:pressed {{
    background-color: #151A26;
    padding-top: 9px;
    padding-bottom: 7px;
}}
QPushButton#btnAccent {{
    background-color: {ACCENT_BLUE};
    border: 1px solid rgba(255, 255, 255, 0.18);
    color: #FFFFFF;
}}
QPushButton#btnAccent:hover {{
    background-color: #2693FF;
}}
QPushButton#btnGreen {{
    background-color: rgba(48, 209, 88, 0.16);
    border: 1px solid rgba(48, 209, 88, 0.48);
    color: {ACCENT_GREEN};
}}
QPushButton#btnGreen:hover {{
    background-color: rgba(48, 209, 88, 0.24);
}}
QPushButton#btnRed {{
    background-color: rgba(255, 69, 58, 0.16);
    border: 1px solid rgba(255, 69, 58, 0.50);
    color: {ACCENT_RED};
}}
QPushButton#btnRed:hover {{
    background-color: rgba(255, 69, 58, 0.25);
}}
QPushButton#btnCyan {{
    background-color: rgba(100, 210, 255, 0.16);
    border: 1px solid rgba(100, 210, 255, 0.48);
    color: {ACCENT_CYAN};
}}
QPushButton#btnPillGhost {{
    background-color: rgba(255, 255, 255, 0.06);
    border: 1px solid rgba(255, 255, 255, 0.10);
    border-radius: 10px;
    padding: 6px 12px;
    font-size: 12px;
}}
QPushButton#btnPillGhost:hover {{
    background-color: rgba(255, 255, 255, 0.12);
}}
QListWidget {{
    background-color: {BG_INPUT};
    border: 1px solid {BORDER_SUBTLE};
    border-radius: 12px;
    padding: 6px;
    outline: none;
}}
QListWidget::item {{
    padding: 10px 12px;
    border-radius: 9px;
    margin: 2px 0;
}}
QListWidget::item:selected {{
    background-color: rgba(10, 132, 255, 0.18);
    border: 1px solid rgba(10, 132, 255, 0.55);
}}
QComboBox, QLineEdit {{
    background-color: {BG_INPUT};
    border: 1px solid {BORDER_SUBTLE};
    border-radius: 10px;
    padding: 7px 11px;
    color: {TEXT_PRIMARY};
}}
QComboBox:focus, QLineEdit:focus {{
    border-color: {ACCENT_BLUE};
}}
QComboBox::drop-down {{
    border: none;
    width: 24px;
}}
QScrollArea {{
    border: none;
    background: transparent;
}}
QScrollBar:vertical {{
    background: transparent;
    width: 6px;
    margin: 2px 0;
}}
QScrollBar::handle:vertical {{
    background: rgba(255, 255, 255, 0.16);
    border-radius: 3px;
    min-height: 24px;
}}
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical {{
    height: 0px;
}}
QSlider::groove:horizontal {{
    height: 6px;
    background: {BG_INPUT};
    border-radius: 3px;
}}
QSlider::handle:horizontal {{
    background: #FFFFFF;
    border: 2px solid {ACCENT_BLUE};
    width: 16px;
    height: 16px;
    margin: -5px 0;
    border-radius: 9px;
}}
QSlider::sub-page:horizontal {{
    background: {ACCENT_BLUE};
    border-radius: 3px;
}}
QCheckBox {{
    spacing: 8px;
    color: {TEXT_PRIMARY};
}}
"""


class SpringValue:
    """Critically-damped Apple-style spring (damping=1.0, response=0.28s) that preserves velocity on retarget."""

    def __init__(self, initial: float = 0.0, response: float = 0.28, damping: float = 1.0) -> None:
        self.value = initial
        self.target = initial
        self.velocity = 0.0
        self.response = max(0.08, response)
        self.damping = damping

    def set_target(self, target: float) -> None:
        self.target = target

    def step(self, dt: float) -> bool:
        dt = min(0.05, max(0.001, dt))
        omega = 2.0 * math.pi / self.response
        k = omega * omega
        c = 2.0 * self.damping * omega
        accel = -k * (self.value - self.target) - c * self.velocity
        self.velocity += accel * dt
        self.value += self.velocity * dt
        if abs(self.value - self.target) < 0.002 and abs(self.velocity) < 0.01:
            self.value = self.target
            self.velocity = 0.0
            return False
        return True


class SegmentedControl(QWidget):
    changed = Signal(int)

    def __init__(self, labels: list[str], parent: Optional[QWidget] = None) -> None:
        super().__init__(parent)
        self.labels = labels
        self.current_idx = 0
        self.setFixedHeight(38)
        self._spring = SpringValue(0.0, response=0.24, damping=1.0)
        self._anim_timer = QTimer(self)
        self._anim_timer.setInterval(16)
        self._anim_timer.timeout.connect(self._tick)

        self._buttons: list[QPushButton] = []
        lay = QHBoxLayout(self)
        lay.setContentsMargins(4, 4, 4, 4)
        lay.setSpacing(2)
        for idx, text in enumerate(labels):
            b = QPushButton(text)
            b.setFlat(True)
            b.setCursor(Qt.CursorShape.PointingHandCursor)
            b.setStyleSheet(
                "QPushButton { background: transparent; border: none; color: #98A2B3; font-weight: 600; font-size: 12px; padding: 4px 8px; }"
                "QPushButton:hover { color: #F5F7FA; }"
            )
            b.clicked.connect(lambda _c=False, i=idx: self.set_index(i))
            self._buttons.append(b)
            lay.addWidget(b, 1)
        self._sync_text_colors()

    def set_index(self, idx: int) -> None:
        if idx < 0 or idx >= len(self.labels):
            return
        if idx != self.current_idx:
            self.current_idx = idx
            self._spring.set_target(float(idx))
            if not self._anim_timer.isActive():
                self._anim_timer.start()
            self._sync_text_colors()
            self.changed.emit(idx)

    def _sync_text_colors(self) -> None:
        for i, b in enumerate(self._buttons):
            col = TEXT_PRIMARY if i == self.current_idx else TEXT_SECONDARY
            b.setStyleSheet(
                f"QPushButton {{ background: transparent; border: none; color: {col}; font-weight: 600; font-size: 12px; padding: 4px 8px; }}"
            )

    def _tick(self) -> None:
        if not self._spring.step(0.016):
            self._anim_timer.stop()
        self.update()

    def paintEvent(self, _ev: Any) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        w = self.width()
        h = self.height()
        # Outer capsule
        p.setBrush(QColor(14, 18, 27))
        p.setPen(QPen(QColor(255, 255, 255, 20), 1))
        p.drawRoundedRect(QRectF(0.5, 0.5, w - 1, h - 1), 11, 11)

        # Sliding glass pill
        n = max(1, len(self.labels))
        pad = 4.0
        seg_w = (w - pad * 2) / n
        pill_x = pad + self._spring.value * seg_w
        pill_rect = QRectF(pill_x, pad, seg_w, h - pad * 2)
        p.setBrush(QColor(34, 42, 60))
        p.setPen(QPen(QColor(255, 255, 255, 34), 1))
        p.drawRoundedRect(pill_rect, 8, 8)


class SpringLevelBar(QWidget):
    def __init__(self, parent: Optional[QWidget] = None) -> None:
        super().__init__(parent)
        self.setFixedHeight(8)
        self._spring = SpringValue(0.0, response=0.14, damping=1.0)
        self._active = True

    def set_level(self, target: float, active: bool) -> None:
        self._active = active
        self._spring.set_target(max(0.0, min(1.0, target if active else 0.0)))
        self._spring.step(0.08)
        self.update()

    def paintEvent(self, _ev: Any) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        r = QRectF(0, 0, self.width(), self.height())
        p.setBrush(QColor(14, 18, 27))
        p.setPen(Qt.PenStyle.NoPen)
        p.drawRoundedRect(r, 4, 4)

        frac = max(0.0, min(1.0, self._spring.value))
        if frac > 0.01:
            fill = QRectF(0, 0, max(8.0, self.width() * frac), self.height())
            col = QColor(ACCENT_GREEN) if self._active else QColor(ACCENT_RED)
            p.setBrush(col)
            p.drawRoundedRect(fill, 4, 4)


def _add_card_shadow(widget: QWidget) -> None:
    eff = QGraphicsDropShadowEffect(widget)
    eff.setBlurRadius(24)
    eff.setOffset(0, 6)
    eff.setColor(QColor(0, 0, 0, 95))
    widget.setGraphicsEffect(eff)


def _rounded_head_pixmap(png_bytes: Optional[bytes], name: str, speaking: bool, size: int = 34) -> QPixmap:
    out = QPixmap(size, size)
    out.fill(Qt.GlobalColor.transparent)
    p = QPainter(out)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform, False)

    path = QPainterPath()
    path.addRoundedRect(QRectF(2, 2, size - 4, size - 4), 8, 8)
    p.setClipPath(path)

    loaded = False
    if png_bytes:
        src = QPixmap()
        if src.loadFromData(png_bytes, "PNG") and not src.isNull():
            p.drawPixmap(2, 2, size - 4, size - 4, src)
            loaded = True

    if not loaded:
        p.fillRect(2, 2, size - 4, size - 4, QColor(34, 42, 60))
        p.setPen(QColor(TEXT_PRIMARY))
        f = QFont("Segoe UI", 11, QFont.Weight.Bold)
        p.setFont(f)
        ch = (name[:1] or "?").upper()
        p.drawText(QRectF(2, 2, size - 4, size - 4), Qt.AlignmentFlag.AlignCenter, ch)

    p.setClipping(False)
    if speaking:
        p.setPen(QPen(QColor(ACCENT_GREEN), 2))
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawRoundedRect(QRectF(1, 1, size - 2, size - 2), 9, 9)
    else:
        p.setPen(QPen(QColor(255, 255, 255, 28), 1))
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawRoundedRect(QRectF(2, 2, size - 4, size - 4), 8, 8)
    p.end()
    return out


class PlayerRowWidget(QFrame):
    def __init__(self, on_toggle_mute: Any, parent: Optional[QWidget] = None) -> None:
        super().__init__(parent)
        self._on_toggle_mute = on_toggle_mute
        self._uuid = ""
        self._muted_by_me = False

        self.setObjectName("playerRow")
        lay = QHBoxLayout(self)
        lay.setContentsMargins(10, 8, 10, 8)
        lay.setSpacing(10)

        self.lbl_head = QLabel()
        self.lbl_head.setFixedSize(36, 36)
        self.lbl_head.setStyleSheet("background: transparent;")
        lay.addWidget(self.lbl_head)

        info = QVBoxLayout()
        info.setContentsMargins(0, 0, 0, 0)
        info.setSpacing(2)
        self.lbl_name = QLabel("")
        self.lbl_name.setStyleSheet(f"font-weight: 600; font-size: 13px; color: {TEXT_PRIMARY}; background: transparent;")
        self.lbl_sub = QLabel("")
        self.lbl_sub.setStyleSheet(f"font-size: 11px; color: {TEXT_SECONDARY}; background: transparent;")
        info.addWidget(self.lbl_name)
        info.addWidget(self.lbl_sub)
        lay.addLayout(info, 1)

        self.btn_mute = QPushButton("Замутить")
        self.btn_mute.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_mute.setFixedHeight(30)
        self.btn_mute.clicked.connect(lambda: self._on_toggle_mute(self._uuid, not self._muted_by_me))
        lay.addWidget(self.btn_mute)

    def bind(self, rp: ov.RosterPlayer, head_bytes: Optional[bytes], dist_text: str, muted_by_me: bool) -> None:
        self._uuid = rp.uuid
        self._muted_by_me = muted_by_me

        obj_name = "playerRowSpeaking" if rp.speaking else "playerRow"
        if self.objectName() != obj_name:
            self.setObjectName(obj_name)
            self.style().unpolish(self)
            self.style().polish(self)

        self.lbl_head.setPixmap(_rounded_head_pixmap(head_bytes, rp.name, rp.speaking, 36))
        self.lbl_name.setText(rp.name)

        badges: list[str] = []
        if rp.speaking:
            badges.append("Говорит")
        elif rp.server_muted:
            badges.append("Мут сервера")
        elif rp.deafened:
            badges.append("Звук выкл")
        elif rp.mic_muted:
            badges.append("Микр. выкл")
        elif rp.in_voice:
            badges.append("В войсе")
        else:
            badges.append("Без войса")
        if rp.group:
            badges.append("Группа")
        if dist_text:
            badges.append(dist_text)
        self.lbl_sub.setText(" • ".join(badges))

        if muted_by_me:
            self.btn_mute.setText("🔇 В муте")
            self.btn_mute.setObjectName("btnRed")
        else:
            self.btn_mute.setText("🔊 Замутить")
            self.btn_mute.setObjectName("btnPillGhost")
        self.btn_mute.style().unpolish(self.btn_mute)
        self.btn_mute.style().polish(self.btn_mute)


def _normalize_pynput_key(key: Any) -> str:
    try:
        char = getattr(key, "char", None)
        if char and isinstance(char, str):
            return char.lower()
        name = getattr(key, "name", None)
        if name:
            return str(name).lower()
    except Exception:
        pass
    return str(key).lower().replace("key.", "").strip("'")


def _pretty_key(k: str) -> str:
    if not k:
        return "Не назначено"
    return k.upper() if len(k) <= 4 else k.capitalize()


def _qt_key_to_name(key: int, text: str) -> str:
    from PySide6.QtCore import Qt as _Qt
    special = {
        _Qt.Key.Key_Space: "space",
        _Qt.Key.Key_Shift: "shift",
        _Qt.Key.Key_Control: "ctrl",
        _Qt.Key.Key_Alt: "alt",
        _Qt.Key.Key_CapsLock: "caps_lock",
        _Qt.Key.Key_Tab: "tab",
        _Qt.Key.Key_Insert: "insert",
        _Qt.Key.Key_Home: "home",
        _Qt.Key.Key_End: "end",
        _Qt.Key.Key_PageUp: "page_up",
        _Qt.Key.Key_PageDown: "page_down",
        _Qt.Key.Key_F1: "f1", _Qt.Key.Key_F2: "f2", _Qt.Key.Key_F3: "f3", _Qt.Key.Key_F4: "f4",
        _Qt.Key.Key_F5: "f5", _Qt.Key.Key_F6: "f6", _Qt.Key.Key_F7: "f7", _Qt.Key.Key_F8: "f8",
        _Qt.Key.Key_F9: "f9", _Qt.Key.Key_F10: "f10", _Qt.Key.Key_F11: "f11", _Qt.Key.Key_F12: "f12",
    }
    if key in special:
        return special[key]
    if text and text.isprintable() and text.strip():
        return text.lower()
    return ""


class BridgeSignals(QObject):
    event = Signal(str, object)
    hotkey_press = Signal(str)
    hotkey_release = Signal(str)


class KeyCaptureDialog(QDialog):
    def __init__(self, label: str, parent: Optional[QWidget] = None) -> None:
        super().__init__(parent)
        self.setWindowTitle("Назначить клавишу")
        self.setFixedSize(340, 150)
        self.captured: Optional[str] = None
        layout = QVBoxLayout(self)
        info = QLabel(f"Нажми клавишу для:\n{label}\n(Esc — отмена, Backspace — сбросить)")
        info.setAlignment(Qt.AlignmentFlag.AlignCenter)
        layout.addWidget(info)

    def keyPressEvent(self, ev: Any) -> None:
        if ev.key() == Qt.Key.Key_Escape:
            self.reject()
            return
        if ev.key() == Qt.Key.Key_Backspace:
            self.captured = ""
            self.accept()
            return
        name = _qt_key_to_name(ev.key(), ev.text())
        if name:
            self.captured = name
            self.accept()


class MiniOverlay(QWidget):
    def __init__(self, window: "MainWindow") -> None:
        super().__init__(None, Qt.WindowType.FramelessWindowHint | Qt.WindowType.WindowStaysOnTopHint | Qt.WindowType.Tool)
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self._win = window
        self._drag_offset: Optional[QPoint] = None

        outer = QVBoxLayout(self)
        outer.setContentsMargins(4, 4, 4, 4)
        pill = QFrame()
        pill.setObjectName("pill")
        row = QHBoxLayout(pill)
        row.setContentsMargins(12, 7, 12, 7)
        row.setSpacing(7)

        self.dot = QLabel("●")
        self.dot.setStyleSheet(f"color: {ACCENT_RED}; font-size: 13px; background: transparent;")
        self.lbl_speakers = QLabel("OnePE")
        self.lbl_speakers.setStyleSheet(f"color: {TEXT_PRIMARY}; font-size: 12px; font-weight: 600; background: transparent;")
        self.lbl_speakers.setMaximumWidth(160)

        self.btn_mic = QPushButton("🎤")
        self.btn_mic.setFixedSize(34, 30)
        self.btn_mic.clicked.connect(self._win.on_toggle_mute)
        self.btn_deaf = QPushButton("🎧")
        self.btn_deaf.setFixedSize(34, 30)
        self.btn_deaf.clicked.connect(self._win.on_toggle_deafen)
        self.btn_whisp = QPushButton("🤫")
        self.btn_whisp.setFixedSize(34, 30)
        self.btn_whisp.clicked.connect(self._win.on_toggle_whisper)
        self.btn_expand = QPushButton("↗")
        self.btn_expand.setFixedSize(30, 30)
        self.btn_expand.setToolTip("Открыть окно")
        self.btn_expand.clicked.connect(self._win.show_main)

        row.addWidget(self.dot)
        row.addWidget(self.lbl_speakers)
        row.addWidget(self.btn_mic)
        row.addWidget(self.btn_deaf)
        row.addWidget(self.btn_whisp)
        row.addWidget(self.btn_expand)
        outer.addWidget(pill)
        self.adjustSize()

    def mousePressEvent(self, ev: Any) -> None:
        if ev.button() == Qt.MouseButton.LeftButton:
            self._drag_offset = ev.globalPosition().toPoint() - self.frameGeometry().topLeft()

    def mouseMoveEvent(self, ev: Any) -> None:
        if self._drag_offset is not None and (ev.buttons() & Qt.MouseButton.LeftButton):
            self.move(ev.globalPosition().toPoint() - self._drag_offset)

    def mouseReleaseEvent(self, _ev: Any) -> None:
        self._drag_offset = None

    def sync(self, connected: bool, muted: bool, deafened: bool, whisper: bool, speakers: list[str]) -> None:
        self.dot.setStyleSheet(
            f"color: {ACCENT_GREEN if connected else ACCENT_RED}; font-size: 13px; background: transparent;"
        )
        if speakers:
            self.lbl_speakers.setText(", ".join(speakers[:2]))
            self.lbl_speakers.setStyleSheet(f"color: {ACCENT_GREEN}; font-size: 12px; font-weight: 600; background: transparent;")
        else:
            self.lbl_speakers.setText("OnePE Voice")
            self.lbl_speakers.setStyleSheet(f"color: {TEXT_SECONDARY}; font-size: 12px; font-weight: 600; background: transparent;")

        self.btn_mic.setObjectName("btnRed" if muted else ("btnCyan" if whisper else "btnGreen"))
        self.btn_deaf.setObjectName("btnRed" if deafened else "btnGreen")
        self.btn_whisp.setObjectName("btnCyan" if whisper else "")
        for b in (self.btn_mic, self.btn_deaf, self.btn_whisp):
            b.style().unpolish(b)
            b.style().polish(b)
        self.adjustSize()


class MainWindow(QMainWindow):
    def __init__(self, state: ov.ClientState, cfg: dict[str, Any]) -> None:
        super().__init__()
        self.state = state
        self.cfg = cfg
        self.binds: dict[str, str] = dict(DEFAULT_BINDS)
        saved_binds = cfg.get("keybinds")
        if isinstance(saved_binds, dict):
            for k in DEFAULT_BINDS:
                if k in saved_binds and isinstance(saved_binds[k], str):
                    self.binds[k] = saved_binds[k].lower()

        self.signals = BridgeSignals()
        self.signals.event.connect(self._on_client_event)
        self.signals.hotkey_press.connect(self._on_hotkey_press)
        self.signals.hotkey_release.connect(self._on_hotkey_release)

        self.client = ov.VoiceClient(state, cfg, on_event=lambda k, p: self.signals.event.emit(k, p))
        self.overlay = MiniOverlay(self)
        self.bind_buttons: dict[str, QPushButton] = {}
        self._player_rows: dict[str, PlayerRowWidget] = {}
        self.hotkey_listener: Any = None
        self.hotkey_status_text = "Глобальные бинды: инициализация..."

        self.setWindowTitle("OnePE Voice")
        self.resize(500, 680)
        self.setMinimumSize(440, 580)

        self._build_ui()
        self._start_hotkeys()
        self._start_backend()

        self.ui_timer = QTimer(self)
        self.ui_timer.timeout.connect(self._refresh_ui)
        self.ui_timer.start(80)

    def _build_ui(self) -> None:
        root = QWidget()
        self.setCentralWidget(root)
        main = QVBoxLayout(root)
        main.setContentsMargins(18, 16, 18, 16)
        main.setSpacing(12)

        # Header
        hdr = QHBoxLayout()
        title_box = QVBoxLayout()
        title_box.setSpacing(2)
        title = QLabel("OnePE Voice")
        tf = QFont("SF Pro Display", 20, QFont.Weight.Bold)
        tf.setLetterSpacing(QFont.SpacingType.PercentageSpacing, 98)
        title.setFont(tf)
        self.lbl_status = QLabel("Подключение...")
        self.lbl_status.setStyleSheet(f"color: {TEXT_SECONDARY}; font-size: 12px;")
        title_box.addWidget(title)
        title_box.addWidget(self.lbl_status)
        hdr.addLayout(title_box)
        hdr.addStretch()
        self.btn_overlay = QPushButton("Оверлей")
        self.btn_overlay.setObjectName("btnPillGhost")
        self.btn_overlay.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_overlay.clicked.connect(self.toggle_overlay)
        hdr.addWidget(self.btn_overlay)
        main.addLayout(hdr)

        # Mute banner (server mute)
        self.mute_banner = QFrame()
        self.mute_banner.setObjectName("muteBanner")
        mb_lay = QHBoxLayout(self.mute_banner)
        mb_lay.setContentsMargins(12, 9, 12, 9)
        self.lbl_mute = QLabel("")
        self.lbl_mute.setStyleSheet(f"color: {ACCENT_RED}; font-weight: 600; background: transparent;")
        self.lbl_mute.setWordWrap(True)
        mb_lay.addWidget(self.lbl_mute)
        self.mute_banner.hide()
        main.addWidget(self.mute_banner)

        # Main glass controls card
        card = QFrame()
        card.setObjectName("glassCard")
        _add_card_shadow(card)
        c_lay = QVBoxLayout(card)
        c_lay.setContentsMargins(14, 14, 14, 14)
        c_lay.setSpacing(10)

        btn_row = QHBoxLayout()
        btn_row.setSpacing(8)
        self.btn_mic = QPushButton("Микрофон: ВКЛ")
        self.btn_mic.setMinimumHeight(44)
        self.btn_mic.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_mic.clicked.connect(self.on_toggle_mute)
        self.btn_deaf = QPushButton("Звук: ВКЛ")
        self.btn_deaf.setMinimumHeight(44)
        self.btn_deaf.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_deaf.clicked.connect(self.on_toggle_deafen)
        self.btn_whisper = QPushButton("Шёпот")
        self.btn_whisper.setMinimumHeight(44)
        self.btn_whisper.setMaximumWidth(98)
        self.btn_whisper.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_whisper.clicked.connect(self.on_toggle_whisper)
        btn_row.addWidget(self.btn_mic, 1)
        btn_row.addWidget(self.btn_deaf, 1)
        btn_row.addWidget(self.btn_whisper)
        c_lay.addLayout(btn_row)

        self.vu_bar = SpringLevelBar()
        c_lay.addWidget(self.vu_bar)
        main.addWidget(card)

        # Manual player selector
        self.cand_box = QFrame()
        self.cand_box.setObjectName("glassCard")
        cb_lay = QHBoxLayout(self.cand_box)
        cb_lay.setContentsMargins(12, 8, 12, 8)
        self.cand_combo = QComboBox()
        btn_pick = QPushButton("Выбрать ник")
        btn_pick.setObjectName("btnAccent")
        btn_pick.clicked.connect(lambda: self.client.select_player(self.cand_combo.currentText()))
        cb_lay.addWidget(QLabel("Ник:"))
        cb_lay.addWidget(self.cand_combo, 1)
        cb_lay.addWidget(btn_pick)
        self.cand_box.hide()
        main.addWidget(self.cand_box)

        # Apple-style spring-animated segmented control + stacked pages
        self.seg = SegmentedControl(["Игроки", "Группы", "Звук", "Бинды"])
        main.addWidget(self.seg)

        self.pages = QStackedWidget()
        self.pages.addWidget(self._build_players_tab())
        self.pages.addWidget(self._build_groups_tab())
        self.pages.addWidget(self._build_audio_tab())
        self.pages.addWidget(self._build_binds_tab())
        self.seg.changed.connect(self.pages.setCurrentIndex)
        main.addWidget(self.pages, 1)

    def _build_players_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(0, 4, 0, 0)
        lay.setSpacing(8)

        self.search_player = QLineEdit()
        self.search_player.setPlaceholderText("Поиск игрока...")
        self.search_player.textChanged.connect(lambda _t: self._refresh_players())
        lay.addWidget(self.search_player)

        self.players_scroll = QScrollArea()
        self.players_scroll.setWidgetResizable(True)
        self.players_container = QWidget()
        self.players_container.setStyleSheet("background: transparent;")
        self.players_vbox = QVBoxLayout(self.players_container)
        self.players_vbox.setContentsMargins(0, 0, 4, 0)
        self.players_vbox.setSpacing(6)
        self.players_empty = QLabel("Нет игроков онлайн")
        self.players_empty.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.players_empty.setStyleSheet(f"color: {TEXT_MUTED}; padding: 24px;")
        self.players_vbox.addWidget(self.players_empty)
        self.players_vbox.addStretch()
        self.players_scroll.setWidget(self.players_container)
        lay.addWidget(self.players_scroll, 1)
        return w

    def _build_groups_tab(self) -> QWidget:
        w = QFrame()
        w.setObjectName("glassCard")
        lay = QVBoxLayout(w)
        lay.setContentsMargins(12, 12, 12, 12)
        lay.setSpacing(10)
        self.group_list = QListWidget()
        self.group_list.itemDoubleClicked.connect(lambda _it: self._join_selected_group())
        lay.addWidget(self.group_list, 1)

        row = QHBoxLayout()
        btn_join = QPushButton("Войти")
        btn_join.setObjectName("btnAccent")
        btn_join.clicked.connect(self._join_selected_group)
        btn_create = QPushButton("Создать")
        btn_create.clicked.connect(self._create_group_dialog)
        btn_leave = QPushButton("Выйти")
        btn_leave.clicked.connect(self.client.leave_group)
        btn_ref = QPushButton("↻")
        btn_ref.setFixedWidth(40)
        btn_ref.clicked.connect(self.client.refresh_groups)
        row.addWidget(btn_join)
        row.addWidget(btn_create)
        row.addWidget(btn_leave)
        row.addWidget(btn_ref)
        lay.addLayout(row)
        return w

    def _build_audio_tab(self) -> QWidget:
        w = QFrame()
        w.setObjectName("glassCard")
        lay = QVBoxLayout(w)
        lay.setContentsMargins(14, 14, 14, 14)
        lay.setSpacing(10)

        lay.addWidget(QLabel("Микрофон"))
        self.in_combo = QComboBox()
        lay.addWidget(self.in_combo)

        lay.addWidget(QLabel("Наушники / колонки"))
        self.out_combo = QComboBox()
        lay.addWidget(self.out_combo)
        self._populate_devices()

        btn_apply_dev = QPushButton("Применить устройства")
        btn_apply_dev.setObjectName("btnAccent")
        btn_apply_dev.clicked.connect(self._apply_devices)
        lay.addWidget(btn_apply_dev)

        self.lbl_gain = QLabel(f"Усиление микрофона: {self.state.mic_gain:.2f}x")
        lay.addWidget(self.lbl_gain)
        self.sld_gain = QSlider(Qt.Orientation.Horizontal)
        self.sld_gain.setRange(20, 400)
        self.sld_gain.setValue(int(self.state.mic_gain * 100))
        self.sld_gain.valueChanged.connect(self._on_gain_changed)
        lay.addWidget(self.sld_gain)

        self.lbl_vol = QLabel(f"Громкость игроков: {self.state.out_vol:.2f}x")
        lay.addWidget(self.lbl_vol)
        self.sld_vol = QSlider(Qt.Orientation.Horizontal)
        self.sld_vol.setRange(0, 300)
        self.sld_vol.setValue(int(self.state.out_vol * 100))
        self.sld_vol.valueChanged.connect(self._on_vol_changed)
        lay.addWidget(self.sld_vol)

        self.chk_ptt = QCheckBox("Режим Push-to-Talk (говорить при удержании клавиши)")
        self.chk_ptt.setChecked(bool(self.cfg.get("ptt_mode", False)))
        self.state.ptt_mode = self.chk_ptt.isChecked()
        self.chk_ptt.toggled.connect(self._on_ptt_toggled)
        lay.addWidget(self.chk_ptt)
        lay.addStretch()
        return w

    def _build_binds_tab(self) -> QWidget:
        w = QFrame()
        w.setObjectName("glassCard")
        lay = QVBoxLayout(w)
        lay.setContentsMargins(14, 14, 14, 14)
        lay.setSpacing(10)

        for action, label in BIND_LABELS:
            row = QHBoxLayout()
            lbl = QLabel(label)
            btn = QPushButton(_pretty_key(self.binds.get(action, "")))
            btn.setMinimumWidth(140)
            btn.clicked.connect(lambda _c=False, a=action, l=label: self._capture_bind(a, l))
            self.bind_buttons[action] = btn
            row.addWidget(lbl, 1)
            row.addWidget(btn)
            lay.addLayout(row)

        self.lbl_hotkey_status = QLabel(self.hotkey_status_text)
        self.lbl_hotkey_status.setStyleSheet(f"color: {TEXT_MUTED}; font-size: 11px;")
        self.lbl_hotkey_status.setWordWrap(True)
        lay.addWidget(self.lbl_hotkey_status)
        lay.addStretch()
        return w

    def _populate_devices(self) -> None:
        self.in_combo.clear()
        self.out_combo.clear()
        self.in_combo.addItem("По умолчанию", None)
        self.out_combo.addItem("По умолчанию", None)
        try:
            devs = sd.query_devices()
            for idx, d in enumerate(devs):
                if d["max_input_channels"] > 0:
                    self.in_combo.addItem(f"{idx}: {d['name']}", idx)
                    if idx == self.state.input_device:
                        self.in_combo.setCurrentIndex(self.in_combo.count() - 1)
                if d["max_output_channels"] > 0:
                    self.out_combo.addItem(f"{idx}: {d['name']}", idx)
                    if idx == self.state.output_device:
                        self.out_combo.setCurrentIndex(self.out_combo.count() - 1)
        except Exception:
            pass

    def _apply_devices(self) -> None:
        self.state.input_device = self.in_combo.currentData()
        self.state.output_device = self.out_combo.currentData()
        self.cfg["input_device"] = self.state.input_device
        self.cfg["output_device"] = self.state.output_device
        ov.save_config(self.cfg)
        self.client.restart_audio()

    def _on_gain_changed(self, value: int) -> None:
        g = value / 100.0
        with self.state.lock:
            self.state.mic_gain = g
        self.lbl_gain.setText(f"Усиление микрофона: {g:.2f}x")
        self.cfg["mic_gain"] = g
        ov.save_config(self.cfg)

    def _on_vol_changed(self, value: int) -> None:
        v = value / 100.0
        with self.state.lock:
            self.state.out_vol = v
        self.lbl_vol.setText(f"Громкость игроков: {v:.2f}x")
        self.cfg["out_vol"] = v
        ov.save_config(self.cfg)

    def _on_ptt_toggled(self, checked: bool) -> None:
        with self.state.lock:
            self.state.ptt_mode = checked
            if not checked:
                self.state.ptt_held = False
        self.cfg["ptt_mode"] = checked
        ov.save_config(self.cfg)

    def _capture_bind(self, action: str, label: str) -> None:
        dlg = KeyCaptureDialog(label, self)
        if dlg.exec() == QDialog.DialogCode.Accepted and dlg.captured is not None:
            self.binds[action] = dlg.captured
            self.bind_buttons[action].setText(_pretty_key(dlg.captured))
            self.cfg["keybinds"] = dict(self.binds)
            ov.save_config(self.cfg)

    def _start_hotkeys(self) -> None:
        try:
            from pynput import keyboard

            def on_press(key: Any) -> None:
                k = _normalize_pynput_key(key)
                if k:
                    self.signals.hotkey_press.emit(k)

            def on_release(key: Any) -> None:
                k = _normalize_pynput_key(key)
                if k:
                    self.signals.hotkey_release.emit(k)

            self.hotkey_listener = keyboard.Listener(on_press=on_press, on_release=on_release)
            self.hotkey_listener.daemon = True
            self.hotkey_listener.start()
            self.hotkey_status_text = "Глобальные бинды активны (работают поверх игры)."
            if os.environ.get("XDG_SESSION_TYPE", "").lower() == "wayland":
                self.hotkey_status_text = "Wayland: глобальные бинды могут быть ограничены системой; внутри окна работают всегда."
        except Exception as e:
            self.hotkey_status_text = f"Глобальные бинды недоступны ({e}). Внутри окна клавиши работают."
        if hasattr(self, "lbl_hotkey_status"):
            self.lbl_hotkey_status.setText(self.hotkey_status_text)

    def _on_hotkey_press(self, key_name: str) -> None:
        if QApplication.activeModalWidget() is not None:
            return
        if self.binds.get("ptt") and key_name == self.binds["ptt"]:
            self.client.set_ptt_held(True)
        if self.binds.get("toggle_mute") and key_name == self.binds["toggle_mute"]:
            self.on_toggle_mute()
        if self.binds.get("toggle_deafen") and key_name == self.binds["toggle_deafen"]:
            self.on_toggle_deafen()
        if self.binds.get("toggle_whisper") and key_name == self.binds["toggle_whisper"]:
            self.on_toggle_whisper()
        if self.binds.get("toggle_overlay") and key_name == self.binds["toggle_overlay"]:
            self.toggle_overlay()

    def _on_hotkey_release(self, key_name: str) -> None:
        if self.binds.get("ptt") and key_name == self.binds["ptt"]:
            self.client.set_ptt_held(False)

    def _start_backend(self) -> None:
        self.client.restart_audio()
        t = threading.Thread(target=lambda: asyncio.run(self.client._ws_loop()), daemon=True)
        t.start()

    def _on_client_event(self, kind: str, payload: Any) -> None:
        if kind == "unmatched" and isinstance(payload, list) and payload:
            self.cand_combo.clear()
            self.cand_combo.addItems(payload)
            self.cand_box.show()
        elif kind == "matched":
            self.cand_box.hide()
        elif kind == "groups":
            self._rebuild_groups()
        elif kind == "error" and isinstance(payload, str):
            QMessageBox.warning(self, "OnePE Voice", payload)

    def _rebuild_groups(self) -> None:
        with self.state.lock:
            items = list(self.state.groups)
            active = self.state.active_group_id
        self.group_list.clear()
        for g in items:
            lock = "🔒 " if g.has_password else ""
            mark = "  • ты здесь" if g.id == active else ""
            it = QListWidgetItem(f"{lock}{g.name} ({g.members} чел.){mark}")
            it.setData(Qt.ItemDataRole.UserRole, g)
            self.group_list.addItem(it)

    def _join_selected_group(self) -> None:
        it = self.group_list.currentItem()
        if it is None:
            return
        g: ov.GroupInfo = it.data(Qt.ItemDataRole.UserRole)
        password = ""
        if g.has_password:
            pw, ok = QInputDialog.getText(self, "Закрытая группа", f"Пароль для «{g.name}»:", QLineEdit.EchoMode.Password)
            if not ok:
                return
            password = pw
        self.client.join_group(g.id, password)

    def _create_group_dialog(self) -> None:
        dlg = QDialog(self)
        dlg.setWindowTitle("Создать группу")
        lay = QVBoxLayout(dlg)
        ed_name = QLineEdit()
        ed_name.setPlaceholderText("Название (1–24 символа)")
        ed_pw = QLineEdit()
        ed_pw.setPlaceholderText("Пароль (необязательно)")
        ed_pw.setEchoMode(QLineEdit.EchoMode.Password)
        lay.addWidget(QLabel("Название группы:"))
        lay.addWidget(ed_name)
        lay.addWidget(QLabel("Пароль:"))
        lay.addWidget(ed_pw)
        btns = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        btns.accepted.connect(dlg.accept)
        btns.rejected.connect(dlg.reject)
        lay.addWidget(btns)
        if dlg.exec() == QDialog.DialogCode.Accepted:
            name = ed_name.text().strip()
            if name:
                self.client.create_group(name, ed_pw.text())

    def _on_toggle_player_mute(self, target_uuid: str, muted: bool) -> None:
        self.client.set_player_muted(target_uuid, muted)
        self._refresh_players()

    def _refresh_players(self) -> None:
        query = self.search_player.text().strip().lower() if hasattr(self, "search_player") else ""
        with self.state.lock:
            sx, sy, sz = self.state.self_x, self.state.self_y, self.state.self_z
            peers_by_uuid = {p.uuid: p for p in self.state.peers.values() if p.uuid}
            roster = list(self.state.roster)
            heads = dict(self.state.heads)
            muted_uuids = set(self.state.muted_uuids)

        filtered = [r for r in roster if not query or query in r.name.lower()]
        filtered.sort(key=lambda r: (0 if r.speaking else (1 if r.in_voice else 2), r.name.lower()))

        seen_uuids = set()
        for r in filtered:
            seen_uuids.add(r.uuid)
            row = self._player_rows.get(r.uuid)
            if row is None:
                row = PlayerRowWidget(self._on_toggle_player_mute)
                self._player_rows[r.uuid] = row
                self.players_vbox.insertWidget(self.players_vbox.count() - 1, row)
            peer = peers_by_uuid.get(r.uuid)
            dist_txt = ""
            if peer is not None and not r.group:
                dist_txt = f"{math.dist((peer.x, peer.y, peer.z), (sx, sy, sz)):.0f} м"
            row.bind(r, heads.get(r.uuid), dist_txt, r.uuid in muted_uuids)
            row.show()

        for uid in list(self._player_rows.keys()):
            if uid not in seen_uuids:
                row = self._player_rows.pop(uid)
                self.players_vbox.removeWidget(row)
                row.deleteLater()

        self.players_empty.setVisible(len(filtered) == 0)

    def on_toggle_mute(self) -> None:
        self.client.toggle_mute()

    def on_toggle_deafen(self) -> None:
        self.client.toggle_deafen()

    def on_toggle_whisper(self) -> None:
        self.client.toggle_whisper()

    def toggle_overlay(self) -> None:
        if self.overlay.isVisible():
            self.overlay.hide()
        else:
            self.overlay.show()
            self.overlay.raise_()

    def show_main(self) -> None:
        self.showNormal()
        self.activateWindow()
        self.raise_()

    def _refresh_ui(self) -> None:
        with self.state.lock:
            conn = self.state.connected
            name = self.state.matched_name
            plat = self.state.matched_platform
            muted = self.state.muted
            deafened = self.state.deafened
            whisper = self.state.whisper
            ptt_mode = self.state.ptt_mode
            ptt_held = self.state.ptt_held
            lvl = self.state.mic_level
            mute_txt = self.state.mute_notice if time.monotonic() < self.state.mute_notice_until else ""
            speakers = [r.name for r in self.state.roster if r.speaking]

        if conn and name:
            self.lbl_status.setText(f"● Подключён: {name} ({plat})")
            self.lbl_status.setStyleSheet(f"color: {ACCENT_GREEN}; font-size: 12px; font-weight: 600;")
        elif conn:
            self.lbl_status.setText("● Ожидание входа на onepe.fun...")
            self.lbl_status.setStyleSheet(f"color: {ACCENT_AMBER}; font-size: 12px; font-weight: 600;")
        else:
            self.lbl_status.setText("● Переподключение к серверу...")
            self.lbl_status.setStyleSheet(f"color: {ACCENT_RED}; font-size: 12px; font-weight: 600;")

        if mute_txt:
            self.lbl_mute.setText(mute_txt)
            self.mute_banner.show()
        else:
            self.mute_banner.hide()

        if muted:
            self.btn_mic.setText("Микрофон: ВЫКЛ")
            self.btn_mic.setObjectName("btnRed")
        elif ptt_mode and not ptt_held:
            self.btn_mic.setText(f"PTT ({_pretty_key(self.binds.get('ptt', ''))})")
            self.btn_mic.setObjectName("")
        elif whisper:
            self.btn_mic.setText("Шёпот: ВКЛ")
            self.btn_mic.setObjectName("btnCyan")
        else:
            self.btn_mic.setText("Микрофон: ВКЛ")
            self.btn_mic.setObjectName("btnGreen")

        self.btn_deaf.setText("Звук: ВЫКЛ" if deafened else "Звук: ВКЛ")
        self.btn_deaf.setObjectName("btnRed" if deafened else "btnGreen")
        self.btn_whisper.setObjectName("btnCyan" if whisper else "")

        for b in (self.btn_mic, self.btn_deaf, self.btn_whisper):
            b.style().unpolish(b)
            b.style().polish(b)

        self.vu_bar.set_level(lvl, not (muted or deafened))
        self.overlay.sync(conn and bool(name), muted, deafened, whisper, speakers)
        self._refresh_players()

    def closeEvent(self, event: Any) -> None:
        self.client.stop_event.set()
        self.client.stop_audio()
        if self.hotkey_listener is not None:
            try:
                self.hotkey_listener.stop()
            except Exception:
                pass
        self.overlay.close()
        event.accept()


def main() -> int:
    if "--cli" in sys.argv:
        sys.argv.remove("--cli")
        return ov.main()

    args = ov.parse_args()
    cfg = ov.load_config()
    install_id = str(cfg.get("install_id") or uuid.uuid4())
    cfg["install_id"] = install_id
    ov.save_config(cfg)

    saved_muted = cfg.get("muted_players")
    muted_set = {str(x) for x in saved_muted} if isinstance(saved_muted, list) else set()

    state = ov.ClientState(
        url=args.url,
        install_id=install_id,
        input_device=cfg.get("input_device"),
        output_device=cfg.get("output_device"),
        mic_gain=float(cfg.get("mic_gain", ov.DEFAULT_MIC_GAIN)),
        out_vol=float(cfg.get("out_vol", ov.DEFAULT_OUT_VOL)),
        auto_name=args.name.strip(),
        muted_uuids=muted_set,
    )

    app = QApplication(sys.argv)
    app.setStyleSheet(QSS)
    win = MainWindow(state, cfg)
    win.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
