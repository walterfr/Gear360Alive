#!/usr/bin/env python3
"""Tests live preview after gallery mode (changeToML -> Browse -> changeToRVF -> stream) on stock SM-R210.

Dry run unless --send. Uses one SUBSCRIBE (TIMEOUT Second-120) renewed every 90 s in the background
and NEVER sends UNSUBSCRIBE (which turns the camera's "Connect to iOS" Wi-Fi off).

Reads the stream in memory only (never writes frames/video to disk), bucketing throughput per second
and summarizing first_15s_avg_kbps vs after_15s_avg_kbps.

Usage:
    python preview_after_ml_step.py --after-ml
    python preview_after_ml_step.py --after-ml --stream high --seconds 30 --send
    python preview_after_ml_step.py --self-test
"""
import argparse
import http.client
import json
import pathlib
import sys
import threading
import time

import list_media
import listen_button_events as events
import ml_step
import probe
import renew_step
import session_step
import shot_once
import soap_query

TIMEOUT_S = renew_step.TIMEOUT_S
RENEW_INTERVAL_S = 90
SETTLE_SECONDS = session_step.SETTLE_SECONDS
DEFAULT_SECONDS = 30
MIN_SECONDS = 5
MAX_SECONDS = 120
STREAM_CHOICES = tuple(
    p.removeprefix("/livestream_").removesuffix(".avi") for p in session_step.STREAM_PATHS
)


def clamp_seconds(value):
    return max(MIN_SECONDS, min(MAX_SECONDS, int(value)))


def summarize_buckets(buckets):
    first_15 = [b["kbps"] for b in buckets if b["second"] < 15]
    after_15 = [b["kbps"] for b in buckets if b["second"] >= 15]
    return {
        "first_15s_avg_kbps": round(sum(first_15) / len(first_15), 2) if first_15 else None,
        "after_15s_avg_kbps": round(sum(after_15) / len(after_15), 2) if after_15 else None,
    }


class StreamTracker:
    """In-memory TTTS chunk counter and per-second throughput bucketer."""

    def __init__(self, clock=time.monotonic):
        self.clock = clock
        self.started = clock()
        self.first = None
        self.bytes = 0
        self.header = b""
        self.tail = b""
        self.chunks = {c.decode(): 0 for c in session_step.CHUNKS}
        self.buckets = []

    def _ensure_bucket(self, sec):
        while len(self.buckets) <= sec:
            self.buckets.append(
                {"second": len(self.buckets), "bytes": 0, "kbps": 0.0, "vd": 0, "au": 0, "vr": 0}
            )
        return self.buckets[sec]

    def feed(self, data, now=None):
        if now is None:
            now = self.clock()
        if self.first is None:
            self.first = now
        sec = max(0, int(now - self.first))
        bucket = self._ensure_bucket(sec)
        n = len(data)
        self.bytes += n
        bucket["bytes"] += n
        if len(self.header) < session_step.HEADER_BYTES:
            self.header = (self.header + data)[:session_step.HEADER_BYTES]
        window = self.tail + data
        vd = window.count(b"00VD")
        au = window.count(b"00AU")
        vr = window.count(b"00VR")
        bucket["vd"] += vd
        bucket["au"] += au
        bucket["vr"] += vr
        self.chunks["00VD"] += vd
        self.chunks["00AU"] += au
        self.chunks["00VR"] += vr
        # Keep up to 3 trailing bytes so 4-byte markers split across reads are counted once.
        self.tail = window[-3:]

    def finalize(self):
        for b in self.buckets:
            b["kbps"] = round((b["bytes"] * 8) / 1000.0, 2)
        summary = summarize_buckets(self.buckets)
        out = {
            "bytes": self.bytes,
            "chunks": dict(self.chunks),
            "buckets": self.buckets,
            **summary,
        }
        if self.first is not None:
            out["first_byte_seconds"] = round(self.first - self.started, 2)
            out["read_seconds"] = round(max(0.0, self.clock() - self.first), 2)
        out.update(session_step.stream_header(self.header))
        video = self.chunks["00VD"]
        if video and self.first is not None:
            out["bytes_per_video_chunk"] = self.bytes // video
            out["video_chunks_per_second"] = round(video / max(out["read_seconds"], 0.01), 1)
        if self.header:
            out["layout"] = session_step.chunk_layout(self.header)
        return out


def read_stream(source_ip, stream_path, seconds=DEFAULT_SECONDS, clock=time.monotonic, read_size=65536):
    """Reads and discards stream_path in memory for `seconds` s after the first byte."""
    tracker = StreamTracker(clock=clock)
    result = {}
    conn = http.client.HTTPConnection(
        soap_query.HOST, session_step.STREAM_PORT, timeout=10, source_address=(source_ip, 0)
    )
    try:
        conn.request("GET", stream_path, headers=session_step.STREAM_HEADERS)
        r = conn.getresponse()
        result["status"] = r.status
        result["content_type"] = r.getheader("Content-Type")
        if r.status not in (200, 206):
            return {**result, **tracker.finalize()}
        while True:
            now = clock()
            if tracker.first is None and now - tracker.started >= seconds + 15:
                result["connect_timeout"] = True
                break
            if tracker.first is not None and now - tracker.first >= seconds:
                break
            data = r.read1(read_size)
            if not data:
                result["ended_by_camera"] = True
                break
            tracker.feed(data)
    except (OSError, http.client.HTTPException) as e:
        result["error"] = type(e).__name__
        result["detail"] = str(e)[:200]
    finally:
        conn.close()
    return {**result, **tracker.finalize()}


def run_session(
    source,
    after_ml,
    stream_path,
    seconds=DEFAULT_SECONDS,
    settle=SETTLE_SECONDS,
    renew_interval=RENEW_INTERVAL_S,
    callback_port=events.CALLBACK_PORT,
    clock=time.monotonic,
    sleep=time.sleep,
    read_size=65536,
):
    report = {
        "after_ml": after_ml,
        "stream_path": stream_path,
        "seconds": seconds,
        "events": [],
        "renewals": [],
        "actions": [],
    }
    lock = threading.Lock()

    def on_event(parsed, raw):
        values = {k: v for k, v in parsed.items() if k not in ("propertyset", "property") and v not in ("NULL", "")}
        stamp = time.strftime("%H:%M:%S")
        with lock:
            report["events"].append({"at": stamp, "values": values})
        print(f"[{stamp}] NOTIFY {values if len(values) < 6 else '(whole state)'}")

    server = events.start_listener(source, callback_port, on_event)
    stop_renew = threading.Event()
    renew_thread = None
    try:
        sub_headers = {
            **events.subscribe_headers(source, server.server_port),
            "TIMEOUT": f"Second-{TIMEOUT_S}",
        }
        sub = events.event_request("SUBSCRIBE", sub_headers, source)
        sid = events.sid_of(sub)
        report["subscribe"] = {
            "status": sub.get("status", sub.get("error")),
            "timeout": renew_step.header(sub, "TIMEOUT"),
            "sid": bool(sid),
        }
        print(f"SUBSCRIBE: {report['subscribe']}")
        if not sid:
            return report

        started = clock()

        def renew_loop():
            while not stop_renew.wait(renew_interval):
                answer = events.event_request("SUBSCRIBE", renew_step.renew_headers(sid, TIMEOUT_S), source)
                entry = {
                    "at": time.strftime("%H:%M:%S"),
                    "after_s": round(clock() - started, 1),
                    "status": answer.get("status", answer.get("error")),
                    "timeout": renew_step.header(answer, "TIMEOUT"),
                    "same_sid": events.sid_of(answer) in (None, sid),
                }
                with lock:
                    report["renewals"].append(entry)
                print(f"renewal: {entry}")
                if answer.get("status") != 200:
                    break

        renew_thread = threading.Thread(target=renew_loop, daemon=True)
        renew_thread.start()

        if after_ml:
            sleep(settle)
            ml = session_step.post_action(source, *ml_step.CHANGE_TO_ML)
            report["actions"].append(
                {"action": "SetOperationState", "state": "changeToML", **{k: ml.get(k) for k in ("status", "error", "seconds")}}
            )
            print(f"changeToML: {report['actions'][-1]}")
            if ml.get("status") != 200:
                return report
            sleep(settle)
            browse = list_media.browse_page(0, source)
            items, total = list_media.parse_didl(browse.get("body", ""))
            report["browse"] = {
                "status": browse.get("status", browse.get("error")),
                "listed": len(items),
                "total": total,
            }
            print(f"Browse: {report['browse']}")
            if browse.get("status") != 200:
                return report

        sleep(settle)
        rvf = session_step.post_action(source, *session_step.CHANGE_TO_RVF)
        report["actions"].append(
            {"action": "SetOperationState", "state": "changeToRVF", **{k: rvf.get(k) for k in ("status", "error", "seconds")}}
        )
        print(f"changeToRVF: {report['actions'][-1]}")
        if rvf.get("status") != 200:
            return report

        sleep(settle)
        info = session_step.post_action(source, *session_step.GET_INFO)
        report["actions"].append(
            {"action": "GetInfomation", **{k: info.get(k) for k in ("status", "error", "seconds")}}
        )
        print(f"GetInfomation: {report['actions'][-1]}")
        if info.get("status") != 200:
            return report

        if stream_path not in (info.get("body") or ""):
            report["stream"] = {"skipped": f"{stream_path} not offered by the camera"}
            print(f"stream skipped: {report['stream']['skipped']}")
        else:
            sleep(settle)
            report["stream"] = read_stream(
                source, stream_path, seconds=seconds, clock=clock, read_size=read_size
            )
            print(
                f"stream: status={report['stream'].get('status')} bytes={report['stream'].get('bytes')} "
                f"first_15s_avg_kbps={report['stream'].get('first_15s_avg_kbps')} "
                f"after_15s_avg_kbps={report['stream'].get('after_15s_avg_kbps')}"
            )
        report["healthy_after_stream"] = soap_query.healthy(source)
    finally:
        # No UNSUBSCRIBE: it turns the camera's "Connect to iOS" Wi-Fi off (2026-11-14).
        stop_renew.set()
        if renew_thread is not None:
            renew_thread.join(timeout=2)
        server.shutdown()
        server.server_close()
    return report


def main(send, after_ml, stream, seconds):
    seconds = clamp_seconds(seconds)
    stream_path = f"/livestream_{stream}.avi"
    print(f"to http://{soap_query.HOST}:{soap_query.CONTROL_PORT}:")
    print(f"  SUBSCRIBE /smp_5_ (CALLBACK port {events.CALLBACK_PORT}, TIMEOUT Second-{TIMEOUT_S}), renew every {RENEW_INTERVAL_S}s")
    if after_ml:
        print(f"  after {SETTLE_SECONDS}s: SetOperationState {ml_step.CHANGE_TO_ML[1]}")
        print(f"  after {SETTLE_SECONDS}s: Browse ObjectID={list_media.CONTAINER} (first page)")
    print(f"  after {SETTLE_SECONDS}s: SetOperationState {session_step.CHANGE_TO_RVF[1]}")
    print(f"  after {SETTLE_SECONDS}s: GetInfomation")
    print(f"  after {SETTLE_SECONDS}s: GET {stream_path} on port {session_step.STREAM_PORT} for {seconds}s in memory only")
    print("  then stop listening: no UNSUBSCRIBE, the subscription lapses by itself; check the camera answers")
    print("  only in Photo mode, with 20% battery or more and a card with space")
    if not send:
        print("dry run: nothing sent")
        return 0

    source = probe.local_ip_for(soap_query.HOST)
    if not probe.same_subnet(source, soap_query.HOST):
        print(f"not on the camera network (source {source}); nothing sent")
        return 2
    if not soap_query.healthy(source):
        print("camera does not answer; nothing sent")
        return 3
    before = shot_once.read_state(source)
    print(f"before: {before}")
    if before is None:
        print("camera state not read; nothing sent")
        return 3
    # Same Photo-only / battery / card guard as companion_step (changeToML in Video mode hung on 2026-11-12).
    found = shot_once.problems(before)
    if found:
        print("NOT SENT:")
        for problem in found:
            print(f"  {problem}")
        return 4

    report = run_session(source, after_ml=after_ml, stream_path=stream_path, seconds=seconds)
    report["before"] = before
    report["after"] = shot_once.read_state(source) if report.get("healthy_after_stream") else None
    out_dir = pathlib.Path(__file__).resolve().parent / "reports"
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"preview-after-ml-{time.strftime('%Y%m%d-%H%M%S')}.json"
    path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"report: {path}")
    return 0 if report.get("healthy_after_stream") else 1


def self_test():
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    assert clamp_seconds(1) == 5
    assert clamp_seconds(30) == 30
    assert clamp_seconds(999) == 120

    # 1. Deterministic 20-second throughput bucketing + split-marker check
    now = [0.0]
    tracker = StreamTracker(clock=lambda: now[0])
    # Seconds 0..14: 10000 bytes/s = 80.0 kbps, with 00VD split across two writes at sec 0
    tracker.feed(b"00", now=0.1)
    tracker.feed(b"VD" + b"\x00" * 9996, now=0.2)
    for sec in range(1, 15):
        tracker.feed(b"00AU" + b"\x00" * 9996, now=float(sec) + 0.5)
    # Seconds 15..19: 2500 bytes/s = 20.0 kbps, with 00VR at sec 15
    for sec in range(15, 20):
        tracker.feed(b"00VR" + b"\x00" * 2496, now=float(sec) + 0.5)
    now[0] = 20.0
    summary = tracker.finalize()
    assert len(summary["buckets"]) == 20, len(summary["buckets"])
    assert summary["buckets"][0] == {"second": 0, "bytes": 10000, "kbps": 80.0, "vd": 1, "au": 0, "vr": 0}
    assert summary["buckets"][15] == {"second": 15, "bytes": 2500, "kbps": 20.0, "vd": 0, "au": 0, "vr": 1}
    assert summary["first_15s_avg_kbps"] == 80.0, summary["first_15s_avg_kbps"]
    assert summary["after_15s_avg_kbps"] == 20.0, summary["after_15s_avg_kbps"]

    # 2. Full sequence against fake ThreadingHTTPServer (/smp_2_, /smp_4_, /smp_5_, and stream)
    seen = []

    def chunk(cid, payload, stamp):
        return cid + len(payload).to_bytes(4, "big") + stamp.to_bytes(8, "big") + payload

    fake_stream = (
        b"TTTS" + bytes(8) + b"VID0" + bytes(12)
        + (1280).to_bytes(4, "big") + (640).to_bytes(4, "big") + b"movi"
        + chunk(b"00VD", b"\x00\x00\x01\x40\x01" + b"\x11" * 120, 8000)
        + chunk(b"00AU", b"\x22" * 20, 8000)
        + chunk(b"00VR", b"\x33" * 24, 8000)
        + chunk(b"00VD", b"\x00\x00\x01\x02\x01" + b"\x44" * 40, 16000)
    )

    class FakeCamera(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == "/livestream_high.avi":
                seen.append("STREAM")
                assert self.headers["User-Agent"] == "Android Linux"
                self.send_response(206)
                self.send_header("Content-Type", "video/x-avi")
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(fake_stream)
                return
            seen.append(f"GET:{self.path}")
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_SUBSCRIBE(self):
            seen.append(
                "RENEW" if self.headers.get("SID") and not self.headers.get("CALLBACK") else "SUBSCRIBE"
            )
            self.send_response(200)
            self.send_header("SID", "uuid:fake")
            self.send_header("TIMEOUT", self.headers.get("TIMEOUT") or "Second-120")
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_UNSUBSCRIBE(self):
            seen.append("UNSUBSCRIBE")
            self.send_response(200)
            self.end_headers()

        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"])).decode()
            action = (self.headers.get("SOAPACTION") or "").split("#")[-1].strip('"')
            if action == "SetOperationState":
                state = shot_once.tag(body, "StateEvent")
                seen.append(f"POST:{action}:{state}")
                reply = b"<u:SetOperationStateResponse/>"
            elif action == "Browse":
                seen.append("POST:Browse")
                reply = (
                    b"<Result>&lt;item id=&quot;8$1&quot;&gt;&lt;dc:title&gt;360_0001.JPG&lt;/dc:title&gt;"
                    b"&lt;res size=&quot;10&quot;&gt;http://127.0.0.1:7679/a.JPG&lt;/res&gt;&lt;/item&gt;"
                    b"</Result><TotalMatches>1</TotalMatches>"
                )
            elif action == "GetInfomation":
                seen.append("POST:GetInfomation")
                reply = b"<QualityHighUrl>http://127.0.0.1:7679/livestream_high.avi</QualityHighUrl>"
            else:
                seen.append(f"POST:{action}")
                reply = b"<ok/>"
            self.send_response(200)
            self.send_header("Content-Length", str(len(reply)))
            self.end_headers()
            self.wfile.write(reply)

        def log_message(self, *args):
            pass

    camera = ThreadingHTTPServer(("127.0.0.1", 0), FakeCamera)
    threading.Thread(target=camera.serve_forever, daemon=True).start()
    saved = (soap_query.HOST, soap_query.CONTROL_PORT, session_step.STREAM_PORT)
    soap_query.HOST = "127.0.0.1"
    soap_query.CONTROL_PORT = camera.server_address[1]
    session_step.STREAM_PORT = camera.server_address[1]
    try:
        # read_size=7 forces TTTS markers across socket read boundaries
        report = run_session(
            "127.0.0.1",
            after_ml=True,
            stream_path="/livestream_high.avi",
            seconds=5,
            settle=0,
            renew_interval=90,
            callback_port=0,
            sleep=lambda _: None,
            read_size=7,
        )
        assert report["subscribe"]["status"] == 200 and report["subscribe"]["timeout"] == "Second-120"
        assert report["browse"] == {"status": 200, "listed": 1, "total": 1}, report["browse"]
        stream = report["stream"]
        assert stream["status"] == 206 and stream["bytes"] == len(fake_stream)
        assert stream["magic"] == "TTTS" and (stream["width"], stream["height"]) == (1280, 640)
        assert stream["chunks"] == {"00VD": 2, "00AU": 1, "00VR": 1}, stream["chunks"]
        assert stream["first_15s_avg_kbps"] is not None and stream["after_15s_avg_kbps"] is None
        assert report["healthy_after_stream"] is True

        order = [s for s in seen if not s.startswith("GET:")]
        assert order == [
            "SUBSCRIBE",
            "POST:SetOperationState:changeToML",
            "POST:Browse",
            "POST:SetOperationState:changeToRVF",
            "POST:GetInfomation",
            "STREAM",
        ], order
        assert "UNSUBSCRIBE" not in seen

        # Also test non-after-ml skips changeToML and Browse, and test >15s stream bucketing via clock
        seen.clear()
        tick = [0.0]

        def jumping_clock():
            val = tick[0]
            tick[0] += 4.0
            return val

        report_fast = run_session(
            "127.0.0.1",
            after_ml=False,
            stream_path="/livestream_high.avi",
            seconds=30,
            settle=0,
            renew_interval=90,
            callback_port=0,
            clock=jumping_clock,
            sleep=lambda _: None,
            read_size=32,
        )
        order_fast = [s for s in seen if not s.startswith("GET:")]
        assert order_fast == [
            "SUBSCRIBE",
            "POST:SetOperationState:changeToRVF",
            "POST:GetInfomation",
            "STREAM",
        ], order_fast
        assert report_fast["stream"]["first_15s_avg_kbps"] is not None
        assert report_fast["stream"]["after_15s_avg_kbps"] is not None
        assert "UNSUBSCRIBE" not in seen
    finally:
        soap_query.HOST, soap_query.CONTROL_PORT, session_step.STREAM_PORT = saved
        camera.shutdown()
        camera.server_close()
    print("self-test ok")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--send", action="store_true")
    parser.add_argument("--after-ml", action="store_true", help="open gallery (changeToML + Browse) before changeToRVF")
    parser.add_argument("--stream", choices=STREAM_CHOICES, default="high")
    parser.add_argument("--seconds", type=int, default=DEFAULT_SECONDS, help=f"stream duration ({MIN_SECONDS}..{MAX_SECONDS}s)")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        sys.exit(0)
    sys.exit(main(args.send, args.after_ml, args.stream, args.seconds))
