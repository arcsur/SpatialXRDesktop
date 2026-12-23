#!/usr/bin/env python3
"""
Automated Live Hardware QA Runner for Spatial XR Desktop (Galaxy Fold + VITURE Luma Ultra).

Features:
- Auto-discovers wireless ADB (`_adb-tls-connect`) or USB device
- Deploys verified APK via scripts/deploy_live.sh (unless --skip-build/--skip-deploy)
- Resets scene cleanly via DEBUG_CMD broadcasts before each test
- Streams real-time SpatialTelemetry JSON from logcat to auto-assert machine-checkable criteria
- Guides user through physical hand gestures and records subjective feel feedback
- Automatically pulls failed/flagged .jsonl traces and optional PNG frames for offline replay
"""

from __future__ import annotations

import argparse
import dataclasses
import datetime
import json
import math
import os
import queue
import re
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple


ROOT_DIR = Path(__file__).resolve().parent.parent
APP_FILES_DIR = "/sdcard/Android/data/com.spatial.xr/files"
JSON_LINE_RE = re.compile(r"(\{.*\})\s*$")


@dataclasses.dataclass
class TestEvaluation:
    passed: bool
    summary: str
    metrics: Dict[str, object] = dataclasses.field(default_factory=dict)


@dataclasses.dataclass
class LiveTestCase:
    test_id: str
    title: str
    setup_windows: int
    setup_options: Dict[str, str]
    instruction: str
    timeout_sec: float
    evaluator: Callable[[List[dict]], TestEvaluation]


def parse_telemetry_line(line: str) -> Optional[dict]:
    """Extract JSON payload from an `adb logcat -s SpatialTelemetry` line."""
    m = JSON_LINE_RE.search(line)
    if not m:
        return None
    try:
        return json.loads(m.group(1))
    except json.JSONDecodeError:
        return None


def _get_win(sample: dict, win_id: int) -> Optional[dict]:
    for w in sample.get("wins", []):
        if w.get("id") == win_id:
            return w
    return None


def eval_t1_tracking_lock(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "L" in s and "R" in s]
    if not frames:
        return TestEvaluation(False, "No telemetry frames received")
    left_seen = sum(1 for s in frames if s["L"].get("tr"))
    right_seen = sum(1 for s in frames if s["R"].get("tr"))
    both_seen = sum(1 for s in frames if s["L"].get("tr") and s["R"].get("tr"))
    max_fps = max((s.get("fps", 0) for s in frames), default=0)
    max_cam_fps = max((s.get("camFps", 0) for s in frames), default=0)
    z_vals = []
    for s in frames:
        for side in ("L", "R"):
            if s[side].get("tr") and "z" in s[side]:
                z_vals.append(s[side]["z"])
    depth_in_range = any(-0.95 <= z <= -0.20 for z in z_vals)
    passed = left_seen >= 3 and right_seen >= 3 and both_seen >= 2 and depth_in_range
    return TestEvaluation(
        passed,
        f"L={left_seen}f R={right_seen}f Both={both_seen}f render={max_fps:.0f}fps cam={max_cam_fps:.0f}fps",
        {"leftFrames": left_seen, "rightFrames": right_seen, "bothFrames": both_seen, "maxFps": max_fps},
    )


def eval_t2_fist_grab_3d_move(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "wins" in s]
    win_start = next((_get_win(s, 1) for s in frames if _get_win(s, 1)), None)
    win_end = next((_get_win(s, 1) for s in reversed(frames) if _get_win(s, 1)), None)
    grabbed = any(s.get("gesture") == "FIST_GRAB" for s in frames)
    if not win_start or not win_end:
        return TestEvaluation(False, "Window #1 missing from telemetry")
    dx = abs(win_end["x"] - win_start["x"])
    dy = abs(win_end["y"] - win_start["y"])
    dz = abs(win_end["z"] - win_start["z"])
    moved = math.sqrt(dx * dx + dy * dy + dz * dz)
    # Orientation must remain locked (identity qy/qx ~ 0)
    orient_drift = abs(win_end.get("qx", 0) - win_start.get("qx", 0)) + abs(win_end.get("qy", 0) - win_start.get("qy", 0))
    passed = grabbed and moved >= 0.12 and orient_drift < 0.05
    return TestEvaluation(
        passed,
        f"grabbed={grabbed} delta3D={moved:.2f}m (dx={dx:.2f}, dy={dy:.2f}, dz={dz:.2f}) rotDrift={orient_drift:.3f}",
        {"grabbed": grabbed, "movedMeters": round(moved, 3), "rotDrift": round(orient_drift, 4)},
    )


def eval_t3_center_body_fist_rejection(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "wins" in s]
    fist_seen = any(s.get("L", {}).get("fist") or s.get("R", {}).get("fist") for s in frames)
    false_grab = any(s.get("gesture") == "FIST_GRAB" for s in frames)
    passed = fist_seen and not false_grab
    return TestEvaluation(
        passed,
        f"fistDetected={fist_seen} falseGrab={false_grab}",
        {"fistDetected": fist_seen, "falseGrab": false_grab},
    )


def eval_t4_two_hand_corner_resize(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "wins" in s]
    win_start = next((_get_win(s, 1) for s in frames if _get_win(s, 1)), None)
    win_end = next((_get_win(s, 1) for s in reversed(frames) if _get_win(s, 1)), None)
    resized_gesture = any(s.get("gesture") == "CORNER_RESIZE" for s in frames)
    if not win_start or not win_end:
        return TestEvaluation(False, "Window #1 missing")
    dw = abs(win_end["w"] - win_start["w"])
    dz = abs(win_end["z"] - win_start["z"])
    rot_drift = abs(win_end.get("qy", 0) - win_start.get("qy", 0))
    passed = resized_gesture and dw >= 0.12 and dz < 0.05 and rot_drift < 0.05
    return TestEvaluation(
        passed,
        f"cornerResize={resized_gesture} dW={dw:.2f}m dZ={dz:.2f}m rotDrift={rot_drift:.3f}",
        {"cornerResize": resized_gesture, "deltaWidth": round(dw, 3), "deltaZ": round(dz, 3)},
    )


def eval_t5_two_hand_edge_rotate(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "wins" in s]
    win_start = next((_get_win(s, 1) for s in frames if _get_win(s, 1)), None)
    win_end = next((_get_win(s, 1) for s in reversed(frames) if _get_win(s, 1)), None)
    rot_gesture = any(s.get("gesture") in ("HORIZONTAL_ROTATION", "VERTICAL_TILT") for s in frames)
    if not win_start or not win_end:
        return TestEvaluation(False, "Window #1 missing")
    max_rot = max(
        (abs((_get_win(s, 1) or {}).get("qy", 0)) + abs((_get_win(s, 1) or {}).get("qx", 0)) for s in frames),
        default=0.0,
    )
    min_z = min(((_get_win(s, 1) or {}).get("z", -1.2) for s in frames), default=-1.2)
    max_z = max(((_get_win(s, 1) or {}).get("z", -1.2) for s in frames), default=-1.2)
    z_drift = max_z - min_z
    # Regression guard: pure rotation must lock depth (zero teleport or depth drift)
    no_depth_drift = max_z < -0.75 and z_drift < 0.12
    passed = rot_gesture and max_rot >= 0.08 and no_depth_drift
    return TestEvaluation(
        passed,
        f"edgeRot={rot_gesture} maxQuatAxis={max_rot:.3f} zRange=[{min_z:.2f}, {max_z:.2f}] noDrift={no_depth_drift}",
        {"edgeRot": rot_gesture, "maxRot": round(max_rot, 3), "maxZ": round(max_z, 3), "zDrift": round(z_drift, 3)},
    )


def eval_t6_clasp_close(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "wins" in s]
    saw_window = any(_get_win(s, 1) is not None for s in frames)
    saw_confirm = any(s.get("gesture") == "CLASP_CLOSE" for s in frames)
    closed_at_end = bool(frames) and (_get_win(frames[-1], 1) is None)
    passed = saw_window and saw_confirm and closed_at_end
    return TestEvaluation(
        passed,
        f"sawWin1={saw_window} sawClaspConfirm={saw_confirm} closedAtEnd={closed_at_end}",
        {"sawConfirm": saw_confirm, "closed": closed_at_end},
    )


def eval_t7_palm_dock_toggle(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "dock" in s]
    if not frames:
        return TestEvaluation(False, "No frames")
    toggles = 0
    prev = frames[0]["dock"]
    for s in frames[1:]:
        cur = s["dock"]
        if cur != prev:
            toggles += 1
            prev = cur
    # Deliberate open (or open+close) without rapid flickering (>= 1 and <= 4 toggles)
    passed = 1 <= toggles <= 4
    return TestEvaluation(
        passed,
        f"dockToggles={toggles} finalDock={frames[-1]['dock']}",
        {"toggles": toggles, "finalDock": frames[-1]["dock"]},
    )


def eval_t8_ar_vr_and_minimal_visuals(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "ar" in s and "vis" in s]
    saw_ar = any(s.get("ar") is True for s in frames)
    saw_min_vis = any(s.get("vis") is False for s in frames)
    two_wins = any(len(s.get("wins", [])) >= 2 for s in frames)
    passed = saw_ar and saw_min_vis and two_wins
    return TestEvaluation(
        passed,
        f"twoWins={two_wins} arMode={saw_ar} minimalVis={saw_min_vis}",
        {"twoWins": two_wins, "arMode": saw_ar, "minimalVis": saw_min_vis},
    )


def eval_t9_6dof_world_lock_and_recenter(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "head" in s and "wins" in s]
    if not frames:
        return TestEvaluation(False, "No 6DoF head telemetry frames")
    in_6dof = any(s.get("pose") == "WORLD_LOCKED" for s in frames)
    max_head_rot = max(
        (abs(s["head"].get("qy", 0.0)) + abs(s["head"].get("qx", 0.0)) for s in frames),
        default=0.0,
    )
    # World-locked window #1 coordinates should remain anchored while head turns
    win_xs = [(_get_win(s, 1) or {}).get("x") for s in frames if _get_win(s, 1) is not None]
    win_zs = [(_get_win(s, 1) or {}).get("z") for s in frames if _get_win(s, 1) is not None]
    win_stable = bool(win_xs) and (max(win_xs) - min(win_xs) < 0.05) and (max(win_zs) - min(win_zs) < 0.05)
    passed = in_6dof and max_head_rot >= 0.12 and win_stable
    return TestEvaluation(
        passed,
        f"6dof={in_6dof} maxHeadRot={max_head_rot:.3f} winStable={win_stable}",
        {"in6DoF": in_6dof, "maxHeadRot": round(max_head_rot, 3), "winStable": win_stable},
    )


def eval_t10_interior_click_and_drag(samples: List[dict]) -> TestEvaluation:
    frames = [s for s in samples if "wins" in s]
    max_clicks = max(((_get_win(s, 1) or {}).get("clicks", 0) for s in frames), default=0)
    max_ink = max(((_get_win(s, 1) or {}).get("ink", 0) for s in frames), default=0)
    false_grab = any(s.get("gesture") == "FIST_GRAB" for s in frames)
    passed = max_clicks >= 1 and max_ink >= 3 and not false_grab
    return TestEvaluation(
        passed,
        f"clicks={max_clicks} inkPts={max_ink} falseGrab={false_grab}",
        {"clicks": max_clicks, "inkPts": max_ink, "falseGrab": false_grab},
    )


def build_test_suite() -> List[LiveTestCase]:
    return [
        LiveTestCase(
            test_id="T1",
            title="Hand Tracking Lock & L/R Identity",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Raise LEFT hand (verify cyan 'L'), then RIGHT hand (amber 'R'), then BOTH hands together at comfortable arm reach.",
            timeout_sec=20.0,
            evaluator=eval_t1_tracking_lock,
        ),
        LiveTestCase(
            test_id="T2",
            title="Top-Edge Fist Grab & 3D Move",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Hold OPEN hand over Window #1 TOP edge (frame glows cyan), close into a FIST, move right & push/pull in depth, then OPEN hand to drop.",
            timeout_sec=25.0,
            evaluator=eval_t2_fist_grab_3d_move,
        ),
        LiveTestCase(
            test_id="T3",
            title="Center-Body Fist Rejection",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Hold open hand over the CENTER of Window #1, close into a FIST, and move slightly. Window MUST stay stationary (no grab).",
            timeout_sec=15.0,
            evaluator=eval_t3_center_body_fist_rejection,
        ),
        LiveTestCase(
            test_id="T4",
            title="Two-Hand Corner Pinch Resize",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Pinch opposing corners (Top-Left + Bottom-Right) of Window #1 with BOTH hands and stretch/shrink. Verify no Z drift or rotation.",
            timeout_sec=25.0,
            evaluator=eval_t4_two_hand_corner_resize,
        ),
        LiveTestCase(
            test_id="T5",
            title="Two-Hand Side-Edge Yaw Rotation",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Pinch LEFT and RIGHT mid-edges of Window #1 with both hands and push right hand deeper to angle the window. Verify pure rotation with ZERO depth shift.",
            timeout_sec=25.0,
            evaluator=eval_t5_two_hand_edge_rotate,
        ),
        LiveTestCase(
            test_id="T6",
            title="Two-Hand Clasp Window Close (400ms Hold)",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Fist-grab Window #1 top edge with primary hand, bring second fist side-by-side within 22cm (do not cover primary hand), hold 400ms until red progress ring completes and closes Window #1.",
            timeout_sec=30.0,
            evaluator=eval_t6_clasp_close,
        ),
        LiveTestCase(
            test_id="T7",
            title="Look-at-Palm Dock Toggle & Cooldown",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full"},
            instruction="Turn either palm toward your eyes for ~0.55s until the purple ring fills to open Apps Dock. Lower palm and repeat to close; verify zero rapid flickering.",
            timeout_sec=20.0,
            evaluator=eval_t7_palm_dock_toggle,
        ),
        LiveTestCase(
            test_id="T8",
            title="Multi-Window Floating AR & Minimal Visuals",
            setup_windows=2,
            setup_options={"mode": "ar", "visuals": "minimal"},
            instruction="Verify 2 windows float transparently over real world (black OLED + clear electrochromic lens) with minimal hand dots (no handles/badges).",
            timeout_sec=15.0,
            evaluator=eval_t8_ar_vr_and_minimal_visuals,
        ),
        LiveTestCase(
            test_id="T9",
            title="6DoF World-Lock Anchor Stability & Recenter",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full", "pose": "6dof"},
            instruction="Turn your head left/right ~30 degrees and lean slightly; verify Window #1 stays anchored in real 3D space (not glued to your face) and remains grabbable.",
            timeout_sec=20.0,
            evaluator=eval_t9_6dof_world_lock_and_recenter,
        ),
        LiveTestCase(
            test_id="T10",
            title="Interior Button Click & Pinch-Drag Accuracy",
            setup_windows=1,
            setup_options={"mode": "vr", "visuals": "full", "pose": "locked"},
            instruction="Point inside Window #1 and pinch-tap BTN A / BTN B, then pinch-drag across the canvas to draw a yellow ink line. Verify zero unintended grab/resize.",
            timeout_sec=20.0,
            evaluator=eval_t10_interior_click_and_drag,
        ),
    ]


class AdbDeviceSession:
    def __init__(self, serial: str):
        self.serial = serial
        self._proc: Optional[subprocess.Popen] = None
        self._queue: queue.Queue[dict] = queue.Queue()
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None

    @staticmethod
    def discover_serial() -> Optional[str]:
        out = subprocess.check_output(["adb", "devices"], text=True)
        lines = [ln.strip() for ln in out.splitlines()[1:] if ln.strip()]
        wireless = [ln.split()[0] for ln in lines if len(ln.split()) >= 2 and ln.split()[1] == "device" and "_adb-tls-connect" in ln]
        if wireless:
            return wireless[0]
        any_dev = [ln.split()[0] for ln in lines if len(ln.split()) >= 2 and ln.split()[1] == "device"]
        return any_dev[0] if any_dev else None

    def adb(self, *args: str, check: bool = False) -> subprocess.CompletedProcess:
        return subprocess.run(["adb", "-s", self.serial, *args], capture_output=True, text=True, check=check)

    def send_debug_cmd(self, cmd: str, **extras: object) -> None:
        args = ["shell", "am", "broadcast", "-a", "com.spatial.xr.DEBUG_CMD", "--es", "cmd", cmd]
        for k, v in extras.items():
            if isinstance(v, int):
                args += ["--ei", k, str(v)]
            else:
                args += ["--es", k, str(v)]
        self.adb(*args)

    def start_telemetry_stream(self) -> None:
        self.adb("logcat", "-c")
        self._stop.clear()
        self._proc = subprocess.Popen(
            ["adb", "-s", self.serial, "logcat", "-s", "SpatialTelemetry:I"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            bufsize=1,
        )

        def _reader():
            assert self._proc is not None and self._proc.stdout is not None
            for line in self._proc.stdout:
                if self._stop.is_set():
                    break
                parsed = parse_telemetry_line(line)
                if parsed is not None:
                    self._queue.put(parsed)

        self._thread = threading.Thread(target=_reader, daemon=True)
        self._thread.start()

    def drain_telemetry(self) -> List[dict]:
        items: List[dict] = []
        while True:
            try:
                items.append(self._queue.get_nowait())
            except queue.Empty:
                break
        return items

    def pull_file(self, remote_path: str, local_path: Path) -> bool:
        local_path.parent.mkdir(parents=True, exist_ok=True)
        res = self.adb("pull", remote_path, str(local_path))
        return res.returncode == 0

    def stop(self) -> None:
        self._stop.set()
        if self._proc:
            self._proc.terminate()
            try:
                self._proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self._proc.kill()
            self._proc = None


def run_interactive_qa(args: argparse.Namespace) -> int:
    serial = args.serial or AdbDeviceSession.discover_serial()
    if not serial:
        print("ERROR: No ADB device connected. Enable wireless debugging on phone first.", file=sys.stderr)
        return 1

    if not args.skip_deploy:
        deploy_cmd = [str(ROOT_DIR / "scripts" / "deploy_live.sh"), "--serial", serial]
        if args.skip_build:
            deploy_cmd.append("--skip-build")
        subprocess.run(deploy_cmd, check=True)

    session = AdbDeviceSession(serial)
    session.start_telemetry_stream()
    if args.preview:
        session.send_debug_cmd("set_options", preview=args.preview)

    suite = build_test_suite()
    if args.tests:
        wanted = {t.strip().upper() for t in args.tests.split(",") if t.strip()}
        suite = [tc for tc in suite if tc.test_id in wanted]

    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    report_dir = ROOT_DIR / "tests" / "live_reports"
    trace_dir = ROOT_DIR / "tests" / "live_traces"
    report_dir.mkdir(parents=True, exist_ok=True)

    report_rows: List[Tuple[LiveTestCase, TestEvaluation, str, Optional[str]]] = []

    try:
        for tc in suite:
            print(f"\n==================== [{tc.test_id}] {tc.title} ====================")
            session.drain_telemetry()
            session.send_debug_cmd("reset_scene", windows=tc.setup_windows)
            if tc.setup_options:
                session.send_debug_cmd("set_options", **tc.setup_options)
            trace_name = f"{ts}_{tc.test_id}"
            session.send_debug_cmd("start_record", name=trace_name)
            time.sleep(0.4)
            session.send_debug_cmd("dump_state")

            print(f"ACTION: {tc.instruction}")
            print(f"Collecting live telemetry for up to {tc.timeout_sec:.0f}s (Ctrl+C to end test early)...")

            collected: List[dict] = []
            start = time.monotonic()
            last_eval = TestEvaluation(False, "Waiting for telemetry...")
            try:
                while (time.monotonic() - start) < tc.timeout_sec:
                    time.sleep(0.25)
                    new_items = session.drain_telemetry()
                    if new_items:
                        collected.extend(new_items)
                        last_eval = tc.evaluator(collected)
                        if last_eval.passed and (time.monotonic() - start) >= 2.0:
                            print(f"  [AUTO-PASS] {last_eval.summary}")
                            break
            except KeyboardInterrupt:
                print("\n  Ended test window early.")

            last_eval = tc.evaluator(collected)
            session.send_debug_cmd("stop_record")
            if args.capture_frames:
                remote_png = f"{APP_FILES_DIR}/frames/{ts}_{tc.test_id}.png"
                session.send_debug_cmd("capture_frame", path=remote_png)
                time.sleep(0.4)
                session.pull_file(remote_png, report_dir / f"{ts}_{tc.test_id}.png")

            status_str = "PASS" if last_eval.passed else "FAIL"
            print(f"AUTO RESULT: [{status_str}] {last_eval.summary}")

            feel = input("User feel feedback [Enter=pass, or type jitter/lag/misaligned/notes]: ").strip()
            if not feel:
                feel = "pass"

            pulled_trace: Optional[str] = None
            if (not last_eval.passed) or feel.lower() != "pass" or args.pull_all_traces:
                remote_trace = f"{APP_FILES_DIR}/traces/{trace_name}.jsonl"
                local_trace = trace_dir / f"{trace_name}.jsonl"
                if session.pull_file(remote_trace, local_trace):
                    pulled_trace = str(local_trace.relative_to(ROOT_DIR))
                    print(f"  Saved trace for offline replay: {pulled_trace}")

            report_rows.append((tc, last_eval, feel, pulled_trace))
    finally:
        session.stop()

    report_path = report_dir / f"live_qa_{ts}.md"
    lines = [
        f"# AXR Live Hardware QA Report ({ts})",
        f"- Device: `{serial}`",
        "",
        "| ID | Test | Auto | Telemetry Summary | User Feel | Trace |",
        "|---|---|---|---|---|---|",
    ]
    for tc, ev, feel, trace in report_rows:
        badge = "PASS" if ev.passed else "FAIL"
        lines.append(f"| {tc.test_id} | {tc.title} | {badge} | {ev.summary} | {feel} | {trace or '-'} |")
    report_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"\nLive QA report written to: {report_path}")
    return 0 if all(ev.passed for _, ev, _, _ in report_rows) else 1


def main() -> int:
    parser = argparse.ArgumentParser(description="AXR Live Hardware QA Runner")
    parser.add_argument("--serial", "-s", help="Explicit ADB serial (defaults to wireless mDNS device)")
    parser.add_argument("--skip-build", action="store_true", help="Skip verify.sh rebuild before deploy")
    parser.add_argument("--skip-deploy", action="store_true", help="Skip APK install/launch")
    parser.add_argument("--tests", help="Comma-separated test IDs, e.g. T1,T2,T5")
    parser.add_argument("--preview", choices=["on", "off"], help="Set on-phone 2D glasses preview mirror")
    parser.add_argument("--capture-frames", action="store_true", help="Capture and pull PNG frame per test")
    parser.add_argument("--pull-all-traces", action="store_true", help="Pull .jsonl traces even on PASS")
    args = parser.parse_args()
    return run_interactive_qa(args)


if __name__ == "__main__":
    sys.exit(main())
