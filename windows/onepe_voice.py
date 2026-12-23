# language: Python 3.9+, file: onepe_voice.py, target: Windows 10/11 (sounddevice + websockets + numpy)
# *protocol parity with OnePEVoiceBridge (BIN 0x01/0x02, 48kHz mono PCM16 LE, 960 samples/20ms)*
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import math
import os
import platform
import queue
import struct
import sys
import threading
import time
import uuid
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Optional

import numpy as np
import sounddevice as sd
import websockets

SAMPLE_RATE = 48000
FRAME_SAMPLES = 960
FRAME_BYTES = FRAME_SAMPLES * 2
BIN_CLIENT_AUDIO = 0x01
BIN_SERVER_AUDIO = 0x02
FLAG_GROUP = 0x01
FLAG_WHISPER = 0x02

DEFAULT_URL = "wss://onepe.fun/ws"

# Tuned to match OnePEVoice Android v1.0.6 balanced profile
DEFAULT_MIC_GAIN = 1.65
DEFAULT_OUT_VOL = 1.0
VAD_BASE_RMS = 470.0
NOISE_FLOOR_MULT = 2.4
ECHO_DUCK_MULTIPLIER = 2.8
VAD_HANGOVER_FRAMES = 10
JITTER_PREROLL_FRAMES = 2
MAX_JITTER_FRAMES = 12


def config_path() -> Path:
    appdata = os.environ.get("APPDATA")
    if appdata:
        base = Path(appdata) / "OnePEVoice"
    else:
        base = Path.home() / ".config" / "onepe_voice"
    base.mkdir(parents=True, exist_ok=True)
    return base / "config.json"


def load_config() -> dict[str, Any]:
    p = config_path()
    if p.exists():
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                return data
        except Exception:
            pass
    return {}


def save_config(cfg: dict[str, Any]) -> None:
    try:
        config_path().write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception:
        pass


@dataclass
class PeerInfo:
    id: int
    name: str
    x: float
    y: float
    z: float
    group: bool
    uuid: str = ""
    speaking: bool = False


@dataclass
class RosterPlayer:
    uuid: str
    id: int
    name: str
    speaking: bool
    in_voice: bool
    mic_muted: bool
    deafened: bool
    server_muted: bool
    muted_by_me: bool
    group: bool


@dataclass
class GroupInfo:
    id: str
    name: str
    has_password: bool
    members: int


@dataclass
class ClientState:
    url: str
    install_id: str
    input_device: Optional[int] = None
    output_device: Optional[int] = None
    mic_gain: float = DEFAULT_MIC_GAIN
    out_vol: float = DEFAULT_OUT_VOL
    auto_name: str = ""

    connected: bool = False
    matched_name: str = ""
    matched_platform: str = ""
    active_group_id: str = ""
    groups: list[GroupInfo] = field(default_factory=list)
    candidates: list[str] = field(default_factory=list)

    muted: bool = False
    deafened: bool = False
    muted_before_deafen: bool = False
    whisper: bool = False
    ptt_mode: bool = False
    ptt_held: bool = False
    mic_level: float = 0.0
    mute_notice: str = ""
    mute_notice_until: float = 0.0

    self_x: float = 0.0
    self_y: float = 0.0
    self_z: float = 0.0
    self_yaw: float = 0.0
    max_distance: float = 48.0
    peers: dict[int, PeerInfo] = field(default_factory=dict)
    roster: list[RosterPlayer] = field(default_factory=list)
    heads: dict[str, bytes] = field(default_factory=dict)
    muted_uuids: set[str] = field(default_factory=set)

    last_remote_audio_ms: float = 0.0
    last_local_speak_ms: float = 0.0
    lock: threading.Lock = field(default_factory=threading.Lock)


class MicDsp:
    """High-pass + adaptive noise gate + echo ducking + gain + soft tanh limiter."""

    def __init__(self, sample_rate: int = SAMPLE_RATE, cutoff_hz: float = 110.0) -> None:
        rc = 1.0 / (2.0 * math.pi * cutoff_hz)
        dt = 1.0 / float(sample_rate)
        self.alpha = rc / (rc + dt)
        self.prev_x = 0.0
        self.prev_y = 0.0
        self.noise_floor = 120.0
        self.hangover = 0

    def process(self, pcm_i16: np.ndarray, gain: float, remote_active: bool) -> Optional[bytes]:
        x = pcm_i16.astype(np.float32)

        # 1st-order high-pass filter removes desk/fan rumble without hurting voice clarity
        y = np.empty_like(x)
        alpha = self.alpha
        px = self.prev_x
        py = self.prev_y
        for i in range(x.shape[0]):
            xi = float(x[i])
            yi = alpha * (py + xi - px)
            y[i] = yi
            px = xi
            py = yi
        self.prev_x = px
        self.prev_y = py

        rms = float(np.sqrt(np.mean(y * y) + 1e-6))

        threshold = max(VAD_BASE_RMS, self.noise_floor * NOISE_FLOOR_MULT)
        if remote_active:
            threshold *= ECHO_DUCK_MULTIPLIER

        if rms >= threshold:
            self.hangover = VAD_HANGOVER_FRAMES
        elif self.hangover > 0:
            self.hangover -= 1
        else:
            # Track ambient floor only during silence
            self.noise_floor = max(40.0, min(900.0, self.noise_floor * 0.96 + rms * 0.04))
            return None

        # Post-gate gain + smooth limiter prevents clipping distortion
        if gain != 1.0:
            y *= float(gain)
        norm = y / 32768.0
        limited = np.tanh(norm) * 32767.0
        out = np.clip(limited, -32768.0, 32767.0).astype(np.int16)
        return out.tobytes()


class SpeakerMixer:
    """Per-speaker jitter buffer with 3D proximity attenuation and stereo panning."""

    def __init__(self, state: ClientState) -> None:
        self.state = state
        self.lock = threading.Lock()
        self.buffers: dict[int, deque[np.ndarray]] = {}
        self.primed: set[int] = set()
        self.last_seen: dict[int, float] = {}

    def push(self, speaker_id: int, flags: int, pcm_bytes: bytes) -> None:
        if len(pcm_bytes) != FRAME_BYTES:
            return
        samples = np.frombuffer(pcm_bytes, dtype="<i2").astype(np.float32)
        now = time.monotonic()
        with self.lock:
            buf = self.buffers.get(speaker_id)
            if buf is None:
                buf = deque(maxlen=MAX_JITTER_FRAMES)
                self.buffers[speaker_id] = buf
            buf.append(samples)
            self.last_seen[speaker_id] = now
            if speaker_id not in self.primed and len(buf) >= JITTER_PREROLL_FRAMES:
                self.primed.add(speaker_id)

    def _compute_gains(self, speaker_id: int) -> tuple[float, float]:
        with self.state.lock:
            peer = self.state.peers.get(speaker_id)
            if peer is not None and peer.uuid and peer.uuid in self.state.muted_uuids:
                return 0.0, 0.0
            sx, sy, sz = self.state.self_x, self.state.self_y, self.state.self_z
            yaw_deg = self.state.self_yaw
            max_dist = max(8.0, self.state.max_distance)
            out_vol = max(0.0, min(3.0, self.state.out_vol))

        if peer is None or peer.group:
            return out_vol, out_vol

        dx = peer.x - sx
        dy = peer.y - sy
        dz = peer.z - sz
        dist = math.sqrt(dx * dx + dy * dy + dz * dz)
        if dist >= max_dist:
            return 0.0, 0.0

        # Smooth cosine distance falloff
        ratio = max(0.0, min(1.0, dist / max_dist))
        att = 0.5 * (1.0 + math.cos(math.pi * ratio)) * out_vol

        # Minecraft yaw: 0=+Z (south), 90=-X (west), 180=-Z (north), 270=+X (east)
        yaw_rad = math.radians(yaw_deg)
        right_x = -math.cos(yaw_rad)
        right_z = -math.sin(yaw_rad)
        horiz = math.sqrt(dx * dx + dz * dz)
        if horiz < 0.35:
            return att, att

        pan = (dx * right_x + dz * right_z) / horiz
        pan = max(-1.0, min(1.0, pan))
        left_gain = att * math.sqrt(0.5 * (1.0 - pan)) * 1.15
        right_gain = att * math.sqrt(0.5 * (1.0 + pan)) * 1.15
        return min(att * 1.25, left_gain), min(att * 1.25, right_gain)

    def pull_stereo(self) -> np.ndarray:
        out = np.zeros((FRAME_SAMPLES, 2), dtype=np.float32)
        now = time.monotonic()
        active_any = False

        with self.lock:
            stale = [sid for sid, t in self.last_seen.items() if now - t > 3.0 and not self.buffers.get(sid)]
            for sid in stale:
                self.buffers.pop(sid, None)
                self.last_seen.pop(sid, None)
                self.primed.discard(sid)

            ready: list[tuple[int, np.ndarray]] = []
            for sid, buf in self.buffers.items():
                if sid not in self.primed:
                    continue
                if buf:
                    ready.append((sid, buf.popleft()))
                else:
                    self.primed.discard(sid)

        for sid, mono in ready:
            lg, rg = self._compute_gains(sid)
            if lg > 0.001 or rg > 0.001:
                out[:, 0] += mono * lg
                out[:, 1] += mono * rg
                active_any = True

        if active_any:
            self.state.last_remote_audio_ms = time.monotonic() * 1000.0
            norm = out / 32768.0
            out = np.tanh(norm) * 32767.0
        return np.clip(out, -32768.0, 32767.0).astype(np.int16)


def encode_client_audio(pcm_bytes: bytes, whisper: bool) -> bytes:
    flags = FLAG_WHISPER if whisper else 0
    return bytes((BIN_CLIENT_AUDIO, flags)) + pcm_bytes


def decode_server_audio(data: bytes) -> Optional[tuple[int, int, bytes]]:
    if len(data) != 6 + FRAME_BYTES or data[0] != BIN_SERVER_AUDIO:
        return None
    speaker_id = struct.unpack_from("<i", data, 1)[0]
    flags = data[5]
    return speaker_id, flags, data[6:]


def print_help() -> None:
    print(
        "\nКоманды:\n"
        "  m                   — вкл/выкл микрофон\n"
        "  d                   — вкл/выкл звук (deafen)\n"
        "  w                   — вкл/выкл шёпот\n"
        "  g                   — показать группы\n"
        "  j <номер>           — войти в группу (если есть 🔒, спросит пароль)\n"
        "  c <имя> [пароль]    — создать группу\n"
        "  l                   — выйти из группы\n"
        "  p <ник>             — выбрать ник вручную\n"
        "  dev                 — выбрать микрофон и вывод\n"
        "  gain <число>        — усиление микрофона (0.2–4.0, сейчас по умолч. 1.65)\n"
        "  vol <число>         — громкость вывода (0.0–3.0, сейчас по умолч. 1.0)\n"
        "  status              — текущее состояние\n"
        "  q                   — выход\n"
    )


def format_status(st: ClientState) -> str:
    with st.lock:
        conn = "ON" if st.connected else "OFF"
        who = f"{st.matched_name} ({st.matched_platform})" if st.matched_name else "не привязан"
        mic = "MUTE" if st.muted else ("WHISPER" if st.whisper else "OPEN")
        spk = "DEAF" if st.deafened else "ON"
        grp = "рядом"
        if st.active_group_id:
            found = next((g.name for g in st.groups if g.id == st.active_group_id), st.active_group_id[:8])
            grp = f"группа: {found}"
        return f"[{conn}] {who} | мик: {mic} | звук: {spk} | {grp} | gain={st.mic_gain:.2f} vol={st.out_vol:.2f}"


def print_groups(st: ClientState) -> None:
    with st.lock:
        items = list(st.groups)
        active = st.active_group_id
    if not items:
        print("[Группы] Пока нет активных групп.")
        return
    print("\n[Группы]:")
    for idx, g in enumerate(items, 1):
        lock = " [🔒]" if g.has_password else ""
        mark = " <-- ты здесь" if g.id == active else ""
        print(f"  {idx}. {g.name}{lock} ({g.members} чел.){mark}")
    print()


class VoiceClient:
    def __init__(self, state: ClientState, cfg: dict[str, Any], on_event: Optional[Any] = None) -> None:
        self.state = state
        self.cfg = cfg
        self.on_event = on_event
        self.mixer = SpeakerMixer(state)
        self.dsp = MicDsp()
        self.tx_queue: queue.Queue[bytes] = queue.Queue(maxsize=40)
        self.ctrl_queue: Optional[asyncio.Queue[dict[str, Any]]] = None
        self.loop: Optional[asyncio.AbstractEventLoop] = None
        self.stop_event = threading.Event()
        self.in_stream: Optional[sd.InputStream] = None
        self.out_stream: Optional[sd.OutputStream] = None
        self.pending_password_group: Optional[GroupInfo] = None

    def _emit(self, kind: str, payload: Any = None) -> None:
        if self.on_event is not None:
            try:
                self.on_event(kind, payload)
            except Exception:
                pass

    def toggle_mute(self) -> None:
        with self.state.lock:
            self.state.muted = not self.state.muted
        self.send_state()
        self._emit("state", None)

    def toggle_deafen(self) -> None:
        with self.state.lock:
            if not self.state.deafened:
                self.state.muted_before_deafen = self.state.muted
                self.state.deafened = True
                self.state.muted = True
            else:
                self.state.deafened = False
                self.state.muted = self.state.muted_before_deafen
        self.send_state()
        self._emit("state", None)

    def toggle_whisper(self) -> None:
        with self.state.lock:
            self.state.whisper = not self.state.whisper
        self._emit("state", None)

    def set_ptt_held(self, held: bool) -> None:
        with self.state.lock:
            self.state.ptt_held = held
        self._emit("state", None)

    def refresh_groups(self) -> None:
        self.send_json_threadsafe({"type": "group_list"})

    def join_group(self, group_id: str, password: str = "") -> None:
        self.send_json_threadsafe({"type": "group_join", "groupId": group_id, "password": password})

    def create_group(self, name: str, password: str = "") -> None:
        self.send_json_threadsafe({"type": "group_create", "name": name[:24], "password": password})

    def leave_group(self) -> None:
        self.send_json_threadsafe({"type": "group_leave"})

    def select_player(self, name: str) -> None:
        self.state.auto_name = name
        self.send_json_threadsafe({"type": "select_player", "name": name})

    def set_player_muted(self, target_uuid: str, muted: bool) -> None:
        if not target_uuid:
            return
        with self.state.lock:
            if muted:
                self.state.muted_uuids.add(target_uuid)
            else:
                self.state.muted_uuids.discard(target_uuid)
            self.cfg["muted_players"] = sorted(self.state.muted_uuids)
        save_config(self.cfg)
        self.send_json_threadsafe({"type": "mute_player", "uuid": target_uuid, "muted": bool(muted)})
        self._emit("roster", None)

    def sync_muted_players(self) -> None:
        with self.state.lock:
            uuids = sorted(self.state.muted_uuids)
        self.send_json_threadsafe({"type": "sync_muted_players", "uuids": uuids})

    def send_json_threadsafe(self, payload: dict[str, Any]) -> None:
        if self.loop is not None and self.ctrl_queue is not None:
            self.loop.call_soon_threadsafe(self.ctrl_queue.put_nowait, payload)

    def send_state(self) -> None:
        with self.state.lock:
            muted = self.state.muted
            deafened = self.state.deafened
        self.send_json_threadsafe({"type": "state", "muted": muted, "deafened": deafened})

    def _on_audio_in(self, indata: np.ndarray, frames: int, _time_info: Any, status: Any) -> None:
        if self.stop_event.is_set() or frames != FRAME_SAMPLES:
            return
        mono = indata[:, 0]
        raw_rms = float(np.sqrt(np.mean(mono.astype(np.float32) ** 2) + 1e-6))
        level = min(1.0, raw_rms / 6000.0)
        with self.state.lock:
            self.state.mic_level = self.state.mic_level * 0.55 + level * 0.45
            if not self.state.connected or not self.state.matched_name:
                return
            if self.state.muted or self.state.deafened:
                return
            if self.state.ptt_mode and not self.state.ptt_held:
                return
            gain = self.state.mic_gain
            whisper = self.state.whisper
            remote_active = (time.monotonic() * 1000.0 - self.state.last_remote_audio_ms) < 260.0

        processed = self.dsp.process(mono, gain=gain, remote_active=remote_active)
        if processed is None:
            return

        self.state.last_local_speak_ms = time.monotonic() * 1000.0
        pkt = encode_client_audio(processed, whisper)
        try:
            self.tx_queue.put_nowait(pkt)
        except queue.Full:
            pass

    def _on_audio_out(self, outdata: np.ndarray, frames: int, _time_info: Any, _status: Any) -> None:
        if self.stop_event.is_set() or frames != FRAME_SAMPLES:
            outdata.fill(0)
            return
        with self.state.lock:
            deafened = self.state.deafened
        if deafened:
            outdata.fill(0)
            return
        outdata[:] = self.mixer.pull_stereo()

    def restart_audio(self) -> None:
        self.stop_audio()
        try:
            self.in_stream = sd.InputStream(
                samplerate=SAMPLE_RATE,
                channels=1,
                dtype="int16",
                blocksize=FRAME_SAMPLES,
                device=self.state.input_device,
                callback=self._on_audio_in,
                latency="low",
            )
            self.out_stream = sd.OutputStream(
                samplerate=SAMPLE_RATE,
                channels=2,
                dtype="int16",
                blocksize=FRAME_SAMPLES,
                device=self.state.output_device,
                callback=self._on_audio_out,
                latency="low",
            )
            self.in_stream.start()
            self.out_stream.start()
            print("[Аудио] Потоки 48kHz / 20ms запущены.")
        except Exception as e:
            print(f"[Аудио] Ошибка открытия устройств: {e}")
            print("[Аудио] Введи 'dev' чтобы выбрать рабочие микрофон и наушники.")

    def stop_audio(self) -> None:
        for attr in ("in_stream", "out_stream"):
            st = getattr(self, attr)
            if st is not None:
                try:
                    st.stop()
                    st.close()
                except Exception:
                    pass
                setattr(self, attr, None)

    def _handle_server_json(self, msg: dict[str, Any]) -> None:
        t = msg.get("type", "")
        if t == "matched":
            with self.state.lock:
                self.state.matched_name = str(msg.get("name", ""))
                self.state.matched_platform = str(msg.get("platform", ""))
                self.state.active_group_id = str(msg.get("groupId", ""))
                self.state.candidates = []
            print(f"\n[Подключён] {self.state.matched_name} ({self.state.matched_platform}) | {msg.get('device', '')}")
            self.send_state()
            self.sync_muted_players()
            self._emit("matched", None)
        elif t == "unmatched":
            reason = str(msg.get("reason", ""))
            cands = [str(x) for x in msg.get("candidates", [])]
            with self.state.lock:
                self.state.matched_name = ""
                self.state.matched_platform = ""
                self.state.candidates = cands
            if cands:
                print(f"\n[Выбор игрока] На твоём IP несколько ников: {', '.join(cands)}")
                print("Введи: p <ник>")
            elif reason == "player_not_found":
                print("\n[Ожидание] Зайди на onepe.fun — привяжу автоматически по IP.")
            self._emit("unmatched", cands)
        elif t == "groups":
            items = [
                GroupInfo(
                    id=str(g.get("id", "")),
                    name=str(g.get("name", "")),
                    has_password=bool(g.get("hasPassword", False)),
                    members=int(g.get("members", 0)),
                )
                for g in msg.get("items", [])
            ]
            with self.state.lock:
                self.state.groups = items
                self.state.active_group_id = str(msg.get("activeGroupId", ""))
            self._emit("groups", None)
        elif t == "positions":
            self_obj = msg.get("self") or {}
            peers_map: dict[int, PeerInfo] = {}
            for po in msg.get("peers", []):
                try:
                    pid = int(po["id"])
                    peers_map[pid] = PeerInfo(
                        id=pid,
                        name=str(po.get("name", "")),
                        x=float(po.get("x", 0.0)),
                        y=float(po.get("y", 0.0)),
                        z=float(po.get("z", 0.0)),
                        group=bool(po.get("group", False)),
                        uuid=str(po.get("uuid", "")),
                        speaking=bool(po.get("speaking", False)),
                    )
                except Exception:
                    continue
            roster_list: list[RosterPlayer] = []
            new_heads: dict[str, bytes] = {}
            for ro in msg.get("roster", []):
                try:
                    ruuid = str(ro.get("uuid", ""))
                    if not ruuid:
                        continue
                    hb64 = ro.get("head")
                    if isinstance(hb64, str) and hb64:
                        try:
                            new_heads[ruuid] = base64.b64decode(hb64)
                        except Exception:
                            pass
                    roster_list.append(
                        RosterPlayer(
                            uuid=ruuid,
                            id=int(ro.get("id", 0)),
                            name=str(ro.get("name", "")),
                            speaking=bool(ro.get("speaking", False)),
                            in_voice=bool(ro.get("inVoice", False)),
                            mic_muted=bool(ro.get("micMuted", False)),
                            deafened=bool(ro.get("deafened", False)),
                            server_muted=bool(ro.get("serverMuted", False)),
                            muted_by_me=bool(ro.get("mutedByMe", False)),
                            group=bool(ro.get("group", False)),
                        )
                    )
                except Exception:
                    continue
            with self.state.lock:
                self.state.max_distance = float(msg.get("maxDistance", 48.0))
                self.state.self_x = float(self_obj.get("x", 0.0))
                self.state.self_y = float(self_obj.get("y", 0.0))
                self.state.self_z = float(self_obj.get("z", 0.0))
                self.state.self_yaw = float(self_obj.get("yaw", 0.0))
                self.state.peers = peers_map
                self.state.roster = roster_list
                if new_heads:
                    self.state.heads.update(new_heads)
            self._emit("positions", None)
        elif t == "muted":
            rem = str(msg.get("remaining", ""))
            reason = str(msg.get("reason", ""))
            extra = f" ({rem})" if rem else ""
            text = f"Мут войса{extra}: {reason}"
            with self.state.lock:
                self.state.mute_notice = text
                self.state.mute_notice_until = time.monotonic() + 7.0
            print(f"\n[{text}]")
            self._emit("muted", text)
        elif t == "error":
            err = str(msg.get("message", "ошибка"))
            print(f"\n[Сервер] {err}")
            self._emit("error", err)

    async def _ws_loop(self) -> None:
        self.loop = asyncio.get_running_loop()
        self.ctrl_queue = asyncio.Queue()
        backoff = 1.0

        while not self.stop_event.is_set():
            try:
                print(f"[Сеть] Подключение к {self.state.url} ...")
                async with websockets.connect(
                    self.state.url,
                    max_size=262144,
                    ping_interval=15,
                    ping_timeout=15,
                ) as ws:
                    backoff = 1.0
                    with self.state.lock:
                        self.state.connected = True
                    os_name = platform.system() or "PC"
                    hello = {
                        "type": "hello",
                        "clientVersion": 2,
                        "installId": self.state.install_id,
                        "manufacturer": os_name,
                        "model": f"{os_name} {platform.release()}",
                        "device": platform.node() or os_name,
                    }
                    await ws.send(json.dumps(hello))
                    if self.state.auto_name:
                        await ws.send(json.dumps({"type": "select_player", "name": self.state.auto_name}))

                    sender = asyncio.create_task(self._tx_worker(ws))
                    receiver = asyncio.create_task(self._rx_worker(ws))
                    done, pending = await asyncio.wait({sender, receiver}, return_when=asyncio.FIRST_COMPLETED)
                    for task in pending:
                        task.cancel()
                    for task in done:
                        exc = task.exception()
                        if exc is not None:
                            raise exc
            except asyncio.CancelledError:
                break
            except Exception as e:
                if self.stop_event.is_set():
                    break
                print(f"[Сеть] Обрыв ({e}). Повтор через {backoff:.0f}с...")
            finally:
                with self.state.lock:
                    self.state.connected = False
            if self.stop_event.is_set():
                break
            await asyncio.sleep(backoff)
            backoff = min(10.0, backoff * 1.6)

    async def _tx_worker(self, ws: Any) -> None:
        assert self.ctrl_queue is not None
        while not self.stop_event.is_set():
            sent = False
            while not self.ctrl_queue.empty():
                msg = self.ctrl_queue.get_nowait()
                await ws.send(json.dumps(msg))
                sent = True
            while not self.tx_queue.empty():
                pkt = self.tx_queue.get_nowait()
                await ws.send(pkt)
                sent = True
            if not sent:
                await asyncio.sleep(0.005)

    async def _rx_worker(self, ws: Any) -> None:
        async for msg in ws:
            if isinstance(msg, bytes):
                decoded = decode_server_audio(msg)
                if decoded is not None:
                    sid, flags, pcm = decoded
                    self.mixer.push(sid, flags, pcm)
            else:
                try:
                    data = json.loads(msg)
                    if isinstance(data, dict):
                        self._handle_server_json(data)
                except Exception:
                    pass

    def _pick_devices(self) -> None:
        devs = sd.query_devices()
        print("\n[Устройства ввода (микрофон)]:")
        ins = []
        for idx, d in enumerate(devs):
            if d["max_input_channels"] > 0:
                ins.append(idx)
                mark = " *" if idx == self.state.input_device else ""
                print(f"  {idx}: {d['name']}{mark}")
        print("\n[Устройства вывода (наушники/колонки)]:")
        outs = []
        for idx, d in enumerate(devs):
            if d["max_output_channels"] > 0:
                outs.append(idx)
                mark = " *" if idx == self.state.output_device else ""
                print(f"  {idx}: {d['name']}{mark}")

        raw_in = input("ID микрофона (Enter — оставить): ").strip()
        if raw_in.isdigit() and int(raw_in) in ins:
            self.state.input_device = int(raw_in)
            self.cfg["input_device"] = self.state.input_device
        raw_out = input("ID вывода (Enter — оставить): ").strip()
        if raw_out.isdigit() and int(raw_out) in outs:
            self.state.output_device = int(raw_out)
            self.cfg["output_device"] = self.state.output_device
        save_config(self.cfg)
        self.restart_audio()

    def _cli_loop(self) -> None:
        print_help()
        print(format_status(self.state))
        while not self.stop_event.is_set():
            try:
                raw = input("> ").strip()
            except (EOFError, KeyboardInterrupt):
                self.stop_event.set()
                break
            if not raw:
                continue

            if self.pending_password_group is not None:
                g = self.pending_password_group
                self.pending_password_group = None
                self.send_json_threadsafe({"type": "group_join", "groupId": g.id, "password": raw})
                print(f"[Группа] Отправляю запрос на вход в '{g.name}'...")
                continue

            parts = raw.split()
            cmd = parts[0].lower()

            if cmd == "q":
                self.stop_event.set()
                break
            elif cmd == "m":
                with self.state.lock:
                    if self.state.deafened:
                        self.state.muted = not self.state.muted
                    else:
                        self.state.muted = not self.state.muted
                self.send_state()
                print(format_status(self.state))
            elif cmd == "d":
                with self.state.lock:
                    if not self.state.deafened:
                        self.state.muted_before_deafen = self.state.muted
                        self.state.deafened = True
                        self.state.muted = True
                    else:
                        self.state.deafened = False
                        self.state.muted = self.state.muted_before_deafen
                self.send_state()
                print(format_status(self.state))
            elif cmd == "w":
                with self.state.lock:
                    self.state.whisper = not self.state.whisper
                print(format_status(self.state))
            elif cmd == "status":
                print(format_status(self.state))
            elif cmd == "help":
                print_help()
            elif cmd == "g":
                self.send_json_threadsafe({"type": "group_list"})
                time.sleep(0.15)
                print_groups(self.state)
            elif cmd == "j" and len(parts) >= 2 and parts[1].isdigit():
                idx = int(parts[1]) - 1
                with self.state.lock:
                    if 0 <= idx < len(self.state.groups):
                        g = self.state.groups[idx]
                    else:
                        g = None
                if g is None:
                    print("[Группа] Неверный номер. Введи 'g'.")
                elif g.has_password:
                    self.pending_password_group = g
                    print(f"[Группа] Введи пароль для '{g.name}':")
                else:
                    self.send_json_threadsafe({"type": "group_join", "groupId": g.id, "password": ""})
            elif cmd == "c" and len(parts) >= 2:
                name = parts[1][:24]
                password = " ".join(parts[2:]) if len(parts) > 2 else ""
                self.send_json_threadsafe({"type": "group_create", "name": name, "password": password})
            elif cmd == "l":
                self.send_json_threadsafe({"type": "group_leave"})
                print("[Группа] Выход из группы...")
            elif cmd == "p" and len(parts) >= 2:
                name = parts[1]
                self.state.auto_name = name
                self.send_json_threadsafe({"type": "select_player", "name": name})
                print(f"[Игрок] Привязка к {name}...")
            elif cmd == "dev":
                self._pick_devices()
            elif cmd == "gain" and len(parts) >= 2:
                try:
                    val = max(0.2, min(4.0, float(parts[1])))
                    with self.state.lock:
                        self.state.mic_gain = val
                    self.cfg["mic_gain"] = val
                    save_config(self.cfg)
                    print(f"[Мик] gain = {val:.2f}")
                except ValueError:
                    print("[Мик] Пример: gain 1.65")
            elif cmd == "vol" and len(parts) >= 2:
                try:
                    val = max(0.0, min(3.0, float(parts[1])))
                    with self.state.lock:
                        self.state.out_vol = val
                    self.cfg["out_vol"] = val
                    save_config(self.cfg)
                    print(f"[Звук] vol = {val:.2f}")
                except ValueError:
                    print("[Звук] Пример: vol 1.0")
            else:
                print("[?] Неизвестная команда. Введи 'help'.")

    def run(self) -> int:
        self.restart_audio()
        cli = threading.Thread(target=self._cli_loop, daemon=True)
        cli.start()
        try:
            asyncio.run(self._ws_loop())
        except KeyboardInterrupt:
            pass
        finally:
            self.stop_event.set()
            self.stop_audio()
        return 0


def parse_args() -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="OnePE Voice client for Windows 10/11")
    ap.add_argument("--url", default=DEFAULT_URL, help="WebSocket URL (default: wss://onepe.fun/ws)")
    ap.add_argument("--name", default="", help="Auto-select player name if multiple share your IP")
    return ap.parse_args()


def main() -> int:
    if sys.platform == "win32":
        try:
            asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())
        except Exception:
            pass

    args = parse_args()
    cfg = load_config()
    install_id = str(cfg.get("install_id") or uuid.uuid4())
    cfg["install_id"] = install_id
    save_config(cfg)

    state = ClientState(
        url=args.url,
        install_id=install_id,
        input_device=cfg.get("input_device"),
        output_device=cfg.get("output_device"),
        mic_gain=float(cfg.get("mic_gain", DEFAULT_MIC_GAIN)),
        out_vol=float(cfg.get("out_vol", DEFAULT_OUT_VOL)),
        auto_name=args.name.strip(),
    )

    print("=== OnePE Voice (Windows 10/11) ===")
    client = VoiceClient(state, cfg)
    return client.run()


if __name__ == "__main__":
    raise SystemExit(main())
