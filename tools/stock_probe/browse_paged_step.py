#!/usr/bin/env python3
"""Tests incremental UPnP Browse pagination (ObjectID=8) on stock Gear 360 (SM-R210).

Dry run unless --send. Measures per-page Browse latency and observes NOTIFY events
(e.g. CaptureStartToML) read-only between pages without sending X_ControllerStatus or UNSUBSCRIBE.

Sequence:
1. Start local NOTIFY listener on port 8059.
2. SUBSCRIBE /smp_5_ with TIMEOUT Second-120, settle 2 s.
3. SetOperationState changeToML, settle 3 s.
4. Paginated Browse of container 8 (StartingIndex=offset, RequestedCount=page_size),
   pausing --pause-ms between pages up to --max-pages.
5. Stop listener cleanly with ZERO UNSUBSCRIBE (leaving subscription to lapse safely).

Usage:
    python browse_paged_step.py --page-size 10
    python browse_paged_step.py --send --page-size 10 --max-pages 20 --pause-ms 100
    python browse_paged_step.py --self-test
"""
import argparse
import http.client
import json
import pathlib
import sys
import threading
import time

import companion_step
import listen_button_events as events
import ml_step
import probe
import renew_step
import session_step
import shot_once
import soap_query
import list_media

TIMEOUT_S = renew_step.TIMEOUT_S
SETTLE_SUBSCRIBE_S = 2
SETTLE_ML_S = session_step.SETTLE_SECONDS
DEFAULT_PAGE_SIZE = 10
MIN_PAGE_SIZE = 1
MAX_PAGE_SIZE = 100
DEFAULT_MAX_PAGES = 20
DEFAULT_PAUSE_MS = 100
MIN_PAUSE_MS = 0
MAX_PAUSE_MS = 5000


def clamp_page_size(value):
    return max(MIN_PAGE_SIZE, min(MAX_PAGE_SIZE, int(value)))


def clamp_pause_ms(value):
    return max(MIN_PAUSE_MS, min(MAX_PAUSE_MS, int(value)))


def clamp_max_pages(value):
    return max(1, int(value))


def browse_page(start, count, source):
    arguments = dict(
        soap_query.BROWSE_ROOT,
        ObjectID=list_media.CONTAINER,
        StartingIndex=str(start),
        RequestedCount=str(count),
    )
    return soap_query.send("Browse", arguments, source)


def run_session(
    source,
    page_size=DEFAULT_PAGE_SIZE,
    max_pages=DEFAULT_MAX_PAGES,
    pause_ms=DEFAULT_PAUSE_MS,
    settle_sub=SETTLE_SUBSCRIBE_S,
    settle_ml=SETTLE_ML_S,
    callback_port=events.CALLBACK_PORT,
    clock=time.monotonic,
    sleep=time.sleep,
):
    page_size = clamp_page_size(page_size)
    max_pages = clamp_max_pages(max_pages)
    pause_ms = clamp_pause_ms(pause_ms)

    report = {
        "page_size": page_size,
        "max_pages": max_pages,
        "pause_ms": pause_ms,
        "events": [],
        "pages": [],
        "items_count": 0,
        "total_matches": 0,
        "capture_requests_seen": 0,
    }
    lock = threading.Lock()
    items = []

    def on_event(parsed, raw):
        values = {
            k: v
            for k, v in parsed.items()
            if k not in ("propertyset", "property") and v not in ("NULL", "")
        }
        stamp = time.strftime("%H:%M:%S")
        with lock:
            first = not report["events"] or "SystemUpdateID" in parsed
            kind = companion_step.classify(parsed, first=first)
            entry = {"at": stamp, "kind": kind, "values": values}
            report["events"].append(entry)
            if kind == "request":
                report["capture_requests_seen"] += 1
        print(f"[{stamp}] NOTIFY {values if len(values) < 6 else '(whole state)'}" + (f" -> {kind}" if kind else ""))

    server = events.start_listener(source, callback_port, on_event)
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

        if settle_sub:
            sleep(settle_sub)

        ml = session_step.post_action(source, *ml_step.CHANGE_TO_ML)
        report["changeToML"] = {k: ml.get(k) for k in ("status", "error", "seconds")}
        print(f"changeToML: {report['changeToML']}")
        if ml.get("status") != 200:
            return report

        if settle_ml:
            sleep(settle_ml)

        with lock:
            last_event_idx = len(report["events"])

        offset = 0
        for page_num in range(1, max_pages + 1):
            t0 = clock()
            resp = browse_page(offset, page_size, source)
            elapsed = round(max(0.0, clock() - t0), 3)
            status = resp.get("status", resp.get("error"))
            page_items, total = list_media.parse_didl(resp.get("body", ""))
            returned = len(page_items)

            with lock:
                events_since_last = list(report["events"][last_event_idx:])
                last_event_idx = len(report["events"])

            page_entry = {
                "page": page_num,
                "start": offset,
                "requested": page_size,
                "returned": returned,
                "total": total,
                "status": status,
                "seconds": elapsed,
                "events_since_last": events_since_last,
            }
            report["pages"].append(page_entry)
            print(
                f"page {page_num}: start={offset} req={page_size} ret={returned}/{total} "
                f"status={status} {elapsed}s events={len(events_since_last)}"
            )

            items.extend(page_items)
            offset += returned
            report["items_count"] = len(items)
            if total:
                report["total_matches"] = total

            if status != 200 or returned == 0 or offset >= total or page_num >= max_pages:
                break
            if pause_ms > 0:
                sleep(pause_ms / 1000.0)

        report["items"] = [companion_step.summary(i) for i in items]
        report["healthy_after"] = soap_query.healthy(source)
    finally:
        # No UNSUBSCRIBE: it turns the camera's "Connect to iOS" Wi-Fi off (2026-11-14).
        server.shutdown()
        server.server_close()
    return report


def save_report(report, out_dir=None):
    target_dir = out_dir or (pathlib.Path(__file__).resolve().parent / "reports")
    target_dir.mkdir(parents=True, exist_ok=True)
    path = target_dir / f"browse-paged-{time.strftime('%Y%m%d-%H%M%S')}.json"
    path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    return path


def main(send, page_size, max_pages, pause_ms):
    page_size = clamp_page_size(page_size)
    max_pages = clamp_max_pages(max_pages)
    pause_ms = clamp_pause_ms(pause_ms)

    sample_args = dict(
        soap_query.BROWSE_ROOT,
        ObjectID=list_media.CONTAINER,
        StartingIndex="0",
        RequestedCount=str(page_size),
    )
    print(f"to http://{soap_query.HOST}:{soap_query.CONTROL_PORT}:")
    print(f"  1. listen NOTIFY on port {events.CALLBACK_PORT}{events.CALLBACK_PATH} (read-only; NO X_ControllerStatus)")
    print(f"  2. SUBSCRIBE {session_step.EVENT_PATH} (TIMEOUT Second-{TIMEOUT_S}), settle {SETTLE_SUBSCRIBE_S}s")
    print(f"  3. POST {soap_query.CONTROL_PATH} SetOperationState {ml_step.CHANGE_TO_ML[1]}, settle {SETTLE_ML_S}s:")
    print(f"     {soap_query.envelope(*ml_step.CHANGE_TO_ML)}")
    print(
        f"  4. paginated Browse ObjectID={list_media.CONTAINER} "
        f"(page_size={page_size}, max_pages={max_pages}, pause_ms={pause_ms}):"
    )
    print(f"     {soap_query.envelope('Browse', sample_args)}")
    print("  5. stop listener with ZERO UNSUBSCRIBE (subscription lapses on its own)")
    print("  guards: Photo mode, battery >= 20%, external card with space")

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
    found = shot_once.problems(before)
    if found:
        print("NOT SENT:")
        for problem in found:
            print(f"  {problem}")
        return 4

    report = run_session(source, page_size=page_size, max_pages=max_pages, pause_ms=pause_ms)
    report["before"] = before
    report["after"] = shot_once.read_state(source) if report.get("healthy_after") else None
    path = save_report(report)
    print(
        f"done: pages={len(report['pages'])} items={report['items_count']}/{report['total_matches']} "
        f"events={len(report['events'])} capture_requests={report['capture_requests_seen']}"
    )
    print(f"report: {path}")
    return 0 if report.get("healthy_after") else 1


def self_test():
    import re
    import tempfile
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    assert clamp_page_size(0) == 1
    assert clamp_page_size(10) == 10
    assert clamp_page_size(500) == 100
    assert clamp_pause_ms(-10) == 0
    assert clamp_pause_ms(100) == 100
    assert clamp_pause_ms(99999) == 5000
    assert clamp_max_pages(0) == 1

    fixtures = pathlib.Path(__file__).resolve().parents[2] / "app/src/test/resources/stock"
    settings_xml = (fixtures / "settings.xml").read_text(encoding="utf-8")
    storage_xml = (fixtures / "storage.xml").read_text(encoding="utf-8")

    all_titles = [f"360_{n:04d}.JPG" for n in range(1, 26)]
    seen = []
    browse_requests = []
    fail_on_start = [None]
    notify_after_start = [0]
    callback_target = [None]

    def send_fake_notify(xml_body):
        host, port = callback_target[0]
        conn = http.client.HTTPConnection(host, port, timeout=3)
        conn.request("NOTIFY", events.CALLBACK_PATH, xml_body.encode("utf-8"), {"SID": "uuid:fake", "SEQ": "1"})
        assert conn.getresponse().status == 200
        conn.close()

    class FakeCamera(BaseHTTPRequestHandler):
        def do_GET(self):
            seen.append(("GET", self.path))
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_SUBSCRIBE(self):
            seen.append(("SUBSCRIBE", self.path, self.headers.get("TIMEOUT")))
            assert self.path == events.EVENT_PATH
            assert self.headers.get("TIMEOUT") == "Second-120"
            callback = self.headers["CALLBACK"].strip("<>").removeprefix("http://")
            hostport, _, _ = callback.partition("/")
            host, _, port = hostport.partition(":")
            callback_target[0] = (host, int(port))
            self.send_response(200)
            self.send_header("SID", "uuid:fake")
            self.send_header("TIMEOUT", "Second-120")
            self.send_header("Content-Length", "0")
            self.end_headers()
            send_fake_notify(
                "<e:propertyset xmlns:e='urn:schemas-upnp-org:event-1-0'>"
                "<e:property><SystemUpdateID>0</SystemUpdateID>"
                "<OperationState>IDLE</OperationState>"
                "<RVF_DEVICE_STATUS>Capture Finished</RVF_DEVICE_STATUS></e:property>"
                "</e:propertyset>"
            )

        def do_UNSUBSCRIBE(self):
            seen.append(("UNSUBSCRIBE", self.path))
            self.send_response(200)
            self.end_headers()

        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"])).decode("utf-8")
            action = (self.headers.get("SOAPACTION") or "").split("#")[-1].strip('"')
            seen.append(("POST", action))
            if action == "X_GetSettingInformation":
                reply = settings_xml.encode("utf-8")
                code = 200
            elif action == "X_GetStorage":
                reply = storage_xml.encode("utf-8")
                code = 200
            elif action == "SetOperationState":
                state = shot_once.tag(body, "StateEvent")
                seen[-1] = ("POST", action, state)
                reply = b"<u:SetOperationStateResponse/>"
                code = 200
            elif action == "Browse":
                obj_id = shot_once.tag(body, "ObjectID")
                start = int(shot_once.tag(body, "StartingIndex") or 0)
                req = int(shot_once.tag(body, "RequestedCount") or 0)
                assert obj_id == "8", obj_id
                browse_requests.append((start, req))
                if fail_on_start[0] is not None and start == fail_on_start[0]:
                    code = 500
                    reply = b"<error>busy</error>"
                else:
                    code = 200
                    chunk = all_titles[start:start + req]
                    rows = "".join(
                        f'&lt;item id="8${start + idx + 1}"&gt;&lt;dc:title&gt;{t}&lt;/dc:title&gt;'
                        f'&lt;res size="1234"&gt;http://127.0.0.1:7679/{t}&lt;/res&gt;&lt;/item&gt;'
                        for idx, t in enumerate(chunk)
                    )
                    reply = (
                        f"<Result>{rows}</Result>"
                        f"<NumberReturned>{len(chunk)}</NumberReturned>"
                        f"<TotalMatches>{len(all_titles)}</TotalMatches>"
                    ).encode("utf-8")
                    if notify_after_start[0] is not None and start == notify_after_start[0]:
                        threading.Timer(
                            0.02,
                            lambda: send_fake_notify(
                                "<e:propertyset xmlns:e='urn:schemas-upnp-org:event-1-0'>"
                                "<e:property><OperationState>CaptureStartToML</OperationState></e:property>"
                                "</e:propertyset>"
                            ),
                        ).start()
            else:
                reply = b"<unexpected/>"
                code = 200

            self.send_response(code)
            self.send_header("Content-Length", str(len(reply)))
            self.end_headers()
            self.wfile.write(reply)

        def log_message(self, *args):
            pass

    camera = ThreadingHTTPServer(("127.0.0.1", 0), FakeCamera)
    threading.Thread(target=camera.serve_forever, daemon=True).start()
    saved = (soap_query.HOST, soap_query.CONTROL_PORT)
    soap_query.HOST = "127.0.0.1"
    soap_query.CONTROL_PORT = camera.server_address[1]
    try:
        # Guard validation against fake camera
        before = shot_once.read_state("127.0.0.1")
        assert before is not None and before["mode"] == "Photo" and shot_once.problems(before) == []
        assert len(shot_once.problems(dict(before, mode="Video"))) == 1

        # 1. Full 3-page Browse (25 items, page_size=10) + NOTIFY between page 1 and page 2
        report = run_session(
            "127.0.0.1",
            page_size=10,
            max_pages=20,
            pause_ms=80,
            settle_sub=0,
            settle_ml=0,
            callback_port=0,
        )
        assert report["subscribe"] == {"status": 200, "timeout": "Second-120", "sid": True}
        assert report["changeToML"]["status"] == 200
        assert browse_requests == [(0, 10), (10, 10), (20, 10)], browse_requests
        assert [(p["page"], p["start"], p["requested"], p["returned"], p["total"], p["status"]) for p in report["pages"]] == [
            (1, 0, 10, 10, 25, 200),
            (2, 10, 10, 10, 25, 200),
            (3, 20, 10, 5, 25, 200),
        ], report["pages"]
        assert all(isinstance(p["seconds"], float) and p["seconds"] >= 0.0 for p in report["pages"])
        assert report["items_count"] == 25 and report["total_matches"] == 25
        assert report["capture_requests_seen"] == 1
        assert len(report["pages"][1]["events_since_last"]) == 1
        assert report["pages"][1]["events_since_last"][0]["kind"] == "request"
        assert report["pages"][1]["events_since_last"][0]["values"]["OperationState"] == "CaptureStartToML"
        assert report["healthy_after"] is True
        assert not any(entry[0] == "UNSUBSCRIBE" for entry in seen), seen
        assert not any(entry[0] == "POST" and entry[1] == "X_ControllerStatus" for entry in seen), seen

        # 2. Verify max_pages stop condition and error early stop
        seen.clear()
        browse_requests.clear()
        notify_after_start[0] = None
        report_cap = run_session(
            "127.0.0.1", page_size=10, max_pages=2, pause_ms=0, settle_sub=0, settle_ml=0, callback_port=0
        )
        assert browse_requests == [(0, 10), (10, 10)], browse_requests
        assert report_cap["items_count"] == 20
        assert not any(entry[0] == "UNSUBSCRIBE" for entry in seen)

        seen.clear()
        browse_requests.clear()
        fail_on_start[0] = 10
        report_err = run_session(
            "127.0.0.1", page_size=10, max_pages=20, pause_ms=0, settle_sub=0, settle_ml=0, callback_port=0
        )
        assert browse_requests == [(0, 10), (10, 10)], browse_requests
        assert [p["status"] for p in report_err["pages"]] == [200, 500]
        assert report_err["items_count"] == 10
        assert not any(entry[0] == "UNSUBSCRIBE" for entry in seen)

        with tempfile.TemporaryDirectory() as tmp:
            out = save_report(report, out_dir=pathlib.Path(tmp))
            assert out.exists() and re.match(r"browse-paged-\d{8}-\d{6}\.json$", out.name)
            loaded = json.loads(out.read_text(encoding="utf-8"))
            assert loaded["items_count"] == 25
    finally:
        soap_query.HOST, soap_query.CONTROL_PORT = saved
        camera.shutdown()
        camera.server_close()

    print("self-test ok")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--send", action="store_true", help="send commands to the camera")
    parser.add_argument(
        "--page-size",
        type=int,
        default=DEFAULT_PAGE_SIZE,
        help=f"items per Browse page ({MIN_PAGE_SIZE}..{MAX_PAGE_SIZE}, default {DEFAULT_PAGE_SIZE})",
    )
    parser.add_argument(
        "--max-pages",
        type=int,
        default=DEFAULT_MAX_PAGES,
        help=f"maximum Browse pages to request (default {DEFAULT_MAX_PAGES})",
    )
    parser.add_argument(
        "--pause-ms",
        type=int,
        default=DEFAULT_PAUSE_MS,
        help=f"pause between pages in ms ({MIN_PAUSE_MS}..{MAX_PAUSE_MS}, default {DEFAULT_PAUSE_MS})",
    )
    parser.add_argument("--self-test", action="store_true", help="run offline self-test against fake server")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        sys.exit(0)
    sys.exit(main(args.send, args.page_size, args.max_pages, args.pause_ms))
