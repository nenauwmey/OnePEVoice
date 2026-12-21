# language: Python 3.9+, file: onepe_gui.py, target: Windows 10/11 & Linux (PySide6 + pynput)
# *dark OnePE theme matching Android APK colors.xml, draggable mini-overlay, customizable hotkeys*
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
from PySide6.QtCore import QPoint, Qt, QTimer, Signal, QObject
from PySide6.QtGui import QFont
from PySide6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QDialog,
    QDialogButtonBox,
    QFrame,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QMessageBox,
    QProgressBar,
    QPushButton,
    QSlider,
    QTabWidget,
    QVBoxLayout,
    QWidget,
)

import onepe_voice as ov

# Exact palette from Android app/src/main/res/values/colors.xml
BG_DARK = "#0D0F14"
BG_CARD = "#161A23"
BG_ELEV = "#1D222E"
BORDER = "#262C3A"
ACCENT_AMBER = "#F59E0B"
ACCENT_ORANGE = "#EA580C"
ACCENT_GREEN = "#22C55E"
ACCENT_BLUE = "#38BDF8"
ACCENT_RED = "#EF4444"
TEXT_PRIMARY = "#F4F6FA"
TEXT_SECONDARY = "#94A0B8"
TEXT_MUTED = "#64708A"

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
    background-color: {BG_DARK};
    color: {TEXT_PRIMARY};
    font-family: "Segoe UI", "Inter", "Roboto", sans-serif;
    font-size: 13px;
}}
QFrame#card {{
    background-color: {BG_CARD};
    border: 1px solid {BORDER};
    border-radius: 14px;
}}
QFrame#pill {{
    background-color: #161A23;
    border: 1px solid {ACCENT_ORANGE};
    border-radius: 18px;
}}
QFrame#muteBanner {{
    background-color: #2A1215;
    border: 1px solid {ACCENT_RED};
    border-radius: 10px;
}}
QTabWidget::pane {{
    border: 1px solid {BORDER};
    border-radius: 12px;
    background-color: {BG_CARD};
    top: -1px;
}}
QTabBar::tab {{
    background-color: {BG_DARK};
    color: {TEXT_SECONDARY};
    padding: 8px 14px;
    margin-right: 4px;
    border-top-left-radius: 10px;
    border-top-right-radius: 10px;
    border: 1px solid transparent;
}}
QTabBar::tab:selected {{
    background-color: {BG_CARD};
    color: {TEXT_PRIMARY};
    border: 1px solid {BORDER};
    border-bottom-color: {BG_CARD};
    font-weight: 600;
}}
QPushButton {{
    background-color: {BG_ELEV};
    color: {TEXT_PRIMARY};
    border: 1px solid {BORDER};
    border-radius: 10px;
    padding: 8px 14px;
    font-weight: 600;
}}
QPushButton:hover {{
    border-color: {ACCENT_ORANGE};
}}
QPushButton:pressed {{
    background-color: #262C3A;
}}
QPushButton#btnAccent {{
    background-color: {ACCENT_ORANGE};
    border-color: {ACCENT_ORANGE};
    color: #FFFFFF;
}}
QPushButton#btnAccent:hover {{
    background-color: #F97316;
}}
QPushButton#btnGreen {{
    background-color: #143321;
    border-color: {ACCENT_GREEN};
    color: {ACCENT_GREEN};
}}
QPushButton#btnRed {{
    background-color: #311518;
    border-color: {ACCENT_RED};
    color: {ACCENT_RED};
}}
QPushButton#btnBlue {{
    background-color: #122938;
    border-color: {ACCENT_BLUE};
    color: {ACCENT_BLUE};
}}
QListWidget {{
    background-color: {BG_DARK};
    border: 1px solid {BORDER};
    border-radius: 10px;
    padding: 4px;
}}
QListWidget::item {{
    padding: 8px 10px;
    border-radius: 8px;
    margin: 2px 0;
}}
QListWidget::item:selected {{
    background-color: {BG_ELEV};
    border: 1px solid {ACCENT_ORANGE};
}}
QComboBox, QLineEdit {{
    background-color: {BG_DARK};
    border: 1px solid {BORDER};
    border-radius: 8px;
    padding: 6px 10px;
    color: {TEXT_PRIMARY};
}}
QComboBox::drop-down {{
    border: none;
    width: 24px;
}}
QProgressBar {{
    background-color: {BG_DARK};
    border: 1px solid {BORDER};
    border-radius: 6px;
    height: 10px;
    text-align: center;
}}
QProgressBar::chunk {{
    background-color: {ACCENT_GREEN};
    border-radius: 5px;
}}
QSlider::groove:horizontal {{
    height: 6px;
    background: {BG_DARK};
    border-radius: 3px;
}}
QSlider::handle:horizontal {{
    background: {ACCENT_ORANGE};
    width: 16px;
    margin: -5px 0;
    border-radius: 8px;
}}
QSlider::sub-page:horizontal {{
    background: {ACCENT_ORANGE};
    border-radius: 3px;
}}
QCheckBox {{
    spacing: 8px;
    color: {TEXT_PRIMARY};
}}
"""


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
        self.setFixedSize(320, 140)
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
        outer.setContentsMargins(0, 0, 0, 0)
        pill = QFrame()
        pill.setObjectName("pill")
        row = QHBoxLayout(pill)
        row.setContentsMargins(10, 6, 10, 6)
        row.setSpacing(6)

        self.dot = QLabel("●")
        self.dot.setStyleSheet(f"color: {ACCENT_RED}; font-size: 14px; background: transparent;")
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

    def sync(self, connected: bool, muted: bool, deafened: bool, whisper: bool) -> None:
        self.dot.setStyleSheet(
            f"color: {ACCENT_GREEN if connected else ACCENT_RED}; font-size: 14px; background: transparent;"
        )
        self.btn_mic.setObjectName("btnRed" if muted else ("btnBlue" if whisper else "btnGreen"))
        self.btn_deaf.setObjectName("btnRed" if deafened else "btnGreen")
        self.btn_whisp.setObjectName("btnBlue" if whisper else "")
        for b in (self.btn_mic, self.btn_deaf, self.btn_whisp):
            b.style().unpolish(b)
            b.style().polish(b)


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
        self.hotkey_listener: Any = None
        self.hotkey_status_text = "Глобальные бинды: инициализация..."

        self.setWindowTitle("OnePE Voice")
        self.resize(470, 620)
        self.setMinimumSize(420, 540)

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
        main.setContentsMargins(16, 16, 16, 16)
        main.setSpacing(12)

        # Header
        hdr = QHBoxLayout()
        title_box = QVBoxLayout()
        title = QLabel("OnePE Voice")
        title.setFont(QFont("Segoe UI", 18, QFont.Weight.Bold))
        self.lbl_status = QLabel("Подключение...")
        self.lbl_status.setStyleSheet(f"color: {TEXT_SECONDARY}; font-size: 12px;")
        title_box.addWidget(title)
        title_box.addWidget(self.lbl_status)
        hdr.addLayout(title_box)
        hdr.addStretch()
        self.btn_overlay = QPushButton("Мини-оверлей")
        self.btn_overlay.clicked.connect(self.toggle_overlay)
        hdr.addWidget(self.btn_overlay)
        main.addLayout(hdr)

        # Mute banner (hidden unless server muted)
        self.mute_banner = QFrame()
        self.mute_banner.setObjectName("muteBanner")
        mb_lay = QHBoxLayout(self.mute_banner)
        mb_lay.setContentsMargins(12, 8, 12, 8)
        self.lbl_mute = QLabel("")
        self.lbl_mute.setStyleSheet(f"color: {ACCENT_RED}; font-weight: 600; background: transparent;")
        self.lbl_mute.setWordWrap(True)
        mb_lay.addWidget(self.lbl_mute)
        self.mute_banner.hide()
        main.addWidget(self.mute_banner)

        # Main controls card
        card = QFrame()
        card.setObjectName("card")
        c_lay = QVBoxLayout(card)
        c_lay.setContentsMargins(14, 14, 14, 14)
        c_lay.setSpacing(10)

        btn_row = QHBoxLayout()
        btn_row.setSpacing(8)
        self.btn_mic = QPushButton("Микрофон: ВКЛ")
        self.btn_mic.setMinimumHeight(46)
        self.btn_mic.clicked.connect(self.on_toggle_mute)
        self.btn_deaf = QPushButton("Звук: ВКЛ")
        self.btn_deaf.setMinimumHeight(46)
        self.btn_deaf.clicked.connect(self.on_toggle_deafen)
        self.btn_whisper = QPushButton("Шёпот")
        self.btn_whisper.setMinimumHeight(46)
        self.btn_whisper.setMaximumWidth(100)
        self.btn_whisper.clicked.connect(self.on_toggle_whisper)
        btn_row.addWidget(self.btn_mic)
        btn_row.addWidget(self.btn_deaf)
        btn_row.addWidget(self.btn_whisper)
        c_lay.addLayout(btn_row)

        self.vu_bar = QProgressBar()
        self.vu_bar.setRange(0, 100)
        self.vu_bar.setValue(0)
        self.vu_bar.setTextVisible(False)
        c_lay.addWidget(self.vu_bar)
        main.addWidget(card)

        # Manual player selector (shown when unmatched with candidates)
        self.cand_box = QFrame()
        self.cand_box.setObjectName("card")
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

        # Tabs
        tabs = QTabWidget()
        tabs.addTab(self._build_groups_tab(), "Группы")
        tabs.addTab(self._build_nearby_tab(), "Рядом")
        tabs.addTab(self._build_audio_tab(), "Звук")
        tabs.addTab(self._build_binds_tab(), "Бинды")
        main.addWidget(tabs, 1)

    def _build_groups_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(12, 12, 12, 12)
        lay.setSpacing(8)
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
        btn_ref.setFixedWidth(38)
        btn_ref.clicked.connect(self.client.refresh_groups)
        row.addWidget(btn_join)
        row.addWidget(btn_create)
        row.addWidget(btn_leave)
        row.addWidget(btn_ref)
        lay.addLayout(row)
        return w

    def _build_nearby_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(12, 12, 12, 12)
        self.nearby_list = QListWidget()
        lay.addWidget(self.nearby_list, 1)
        return w

    def _build_audio_tab(self) -> QWidget:
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(14, 14, 14, 14)
        lay.setSpacing(10)

        lay.addWidget(QLabel("Микрофон:"))
        self.in_combo = QComboBox()
        lay.addWidget(self.in_combo)

        lay.addWidget(QLabel("Наушники / колонки:"))
        self.out_combo = QComboBox()
        lay.addWidget(self.out_combo)
        self._populate_devices()

        btn_apply_dev = QPushButton("Применить устройства")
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

        self.chk_ptt = QCheckBox("Режим Push-to-Talk (говорить только при удержании клавиши)")
        self.chk_ptt.setChecked(bool(self.cfg.get("ptt_mode", False)))
        self.state.ptt_mode = self.chk_ptt.isChecked()
        self.chk_ptt.toggled.connect(self._on_ptt_toggled)
        lay.addWidget(self.chk_ptt)
        lay.addStretch()
        return w

    def _build_binds_tab(self) -> QWidget:
        w = QWidget()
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
            sx, sy, sz = self.state.self_x, self.state.self_y, self.state.self_z
            peers = list(self.state.peers.values())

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
            self.btn_mic.setObjectName("btnBlue")
        else:
            self.btn_mic.setText("Микрофон: ВКЛ")
            self.btn_mic.setObjectName("btnGreen")

        self.btn_deaf.setText("Звук: ВЫКЛ" if deafened else "Звук: ВКЛ")
        self.btn_deaf.setObjectName("btnRed" if deafened else "btnGreen")
        self.btn_whisper.setObjectName("btnBlue" if whisper else "")

        for b in (self.btn_mic, self.btn_deaf, self.btn_whisper):
            b.style().unpolish(b)
            b.style().polish(b)

        self.vu_bar.setValue(0 if (muted or deafened) else int(min(100, lvl * 100)))
        self.overlay.sync(conn and bool(name), muted, deafened, whisper)

        # Nearby list update (lightweight diff)
        lines = []
        for p in sorted(peers, key=lambda x: math.dist((x.x, x.y, x.z), (sx, sy, sz))):
            d = math.dist((p.x, p.y, p.z), (sx, sy, sz))
            tag = " [группа]" if p.group else f" • {d:.1f} м"
            lines.append(f"{p.name}{tag}")
        cur = [self.nearby_list.item(i).text() for i in range(self.nearby_list.count())]
        if lines != cur:
            self.nearby_list.clear()
            self.nearby_list.addItems(lines or ["Никого рядом нет"])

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

    state = ov.ClientState(
        url=args.url,
        install_id=install_id,
        input_device=cfg.get("input_device"),
        output_device=cfg.get("output_device"),
        mic_gain=float(cfg.get("mic_gain", ov.DEFAULT_MIC_GAIN)),
        out_vol=float(cfg.get("out_vol", ov.DEFAULT_OUT_VOL)),
        auto_name=args.name.strip(),
    )

    app = QApplication(sys.argv)
    app.setStyleSheet(QSS)
    win = MainWindow(state, cfg)
    win.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
