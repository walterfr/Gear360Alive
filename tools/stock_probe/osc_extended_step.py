#!/usr/bin/env python3
"""Extended OSC v1 probe for a stock Gear 360 (SM-R210) in "Connect to Street View" mode.
Dry run unless --send.

Allowed commands are strictly limited to ALLOWED (never camera.delete or camera.reset).
setOptions is strictly limited to key "hdr" with values in {"off", "hdr"}, only after
querying camera.getOptions(["hdr", "hdrSupport"]) and verifying support.

Usage:
    python osc_extended_step.py --step list
    python osc_extended_step.py --step metadata --file SAM_0306.JPG
    python osc_extended_step.py --step hdr --hdr hdr
    python osc_extended_step.py --self-test
"""
import argparse
import json
import pathlib
import re
import sys
import threading
import time

import osc_step
import probe

DEFAULT_ENTRY_COUNT = 10
MIN_ENTRY_COUNT = 1
MAX_ENTRY_COUNT = 50
DEFAULT_HDR = "hdr"
ALLOWED_HDR_VALUES = {"off", "hdr"}

# Strict command allow-list: never allow camera.delete or camera.reset.
ALLOWED = {
    "camera.startSession",
    "camera.closeSession",
    "camera.getOptions",
    "camera.listImages",
    "camera.getMetadata",
    "camera.setOptions",
}

_SERIAL_BODY_RE = re.compile(r'("serial(?:Number|_number)?"\s*:\s*)"[^"]*"', re.IGNORECASE)


def clamp_entry_count(value):
    return max(MIN_ENTRY_COUNT, min(MAX_ENTRY_COUNT, int(value)))


def validate_set_options(options):
    if not isinstance(options, dict) or set(options.keys()) != {"hdr"}:
        raise ValueError(f"only 'hdr' option is allowed in setOptions: {options!r}")
    value = options["hdr"]
    if not isinstance(value, str) or value not in ALLOWED_HDR_VALUES:
        raise ValueError(f"hdr value not allowed: {value!r}")
    return value


def command(name, parameters):
    if name not in ALLOWED:
        raise ValueError(f"command not allowed: {name}")
    if name == "camera.setOptions":
        validate_set_options((parameters or {}).get("options"))
    return osc_step.request("POST", "/osc/commands/execute", {"name": name, "parameters": parameters})


def set_hdr(session, value, hdr_support):
    validate_set_options({"hdr": value})
    if not isinstance(hdr_support, (list, tuple, set)) or value not in hdr_support:
        raise ValueError(f"requested hdr={value!r} is not in hdrSupport={hdr_support!r}")
    return command("camera.setOptions", {"sessionId": session, "options": {"hdr": value}})


def sanitize_report(value):
    """Recursively strip serialNumber and any key containing 'serial' before saving."""
    if isinstance(value, list):
        return [sanitize_report(item) for item in value]
    if isinstance(value, dict):
        cleaned = {}
        for k, v in value.items():
            if "serial" in str(k).lower():
                continue
            if k == "body" and isinstance(v, str):
                try:
                    parsed = json.loads(v)
                except ValueError:
                    cleaned[k] = _SERIAL_BODY_RE.sub(r'\1"<redacted>"', v)
                else:
                    cleaned[k] = json.dumps(sanitize_report(parsed))
            else:
                cleaned[k] = sanitize_report(v)
        return cleaned
    return value


def run_step(
    step,
    file_uri=osc_step.CARD_DIR + osc_step.DEFAULT_FILE,
    entry_count=DEFAULT_ENTRY_COUNT,
    hdr=DEFAULT_HDR,
    settle=osc_step.SETTLE_SECONDS,
):
    """Runs one OSC extended step and always closes any opened session in finally."""
    count = clamp_entry_count(entry_count)
    report = {
        "step": step,
        "healthy_before": osc_step.healthy(),
        "state": osc_step.request("POST", "/osc/state", {}),
    }
    started = command("camera.startSession", {})
    report["startSession"] = started
    session = started.get("json", {}).get("results", {}).get("sessionId")
    report["sessionId"] = session
    if session:
        try:
            if settle > 0:
                time.sleep(settle)
            if step == "list":
                report["listImages"] = command(
                    "camera.listImages",
                    {"entryCount": count, "includeThumb": False},
                )
            elif step == "metadata":
                report["getMetadata"] = command(
                    "camera.getMetadata",
                    {"fileUri": file_uri},
                )
            elif step == "hdr":
                opts_resp = command(
                    "camera.getOptions",
                    {"sessionId": session, "optionNames": ["hdr", "hdrSupport"]},
                )
                report["getOptions"] = opts_resp
                options = opts_resp.get("json", {}).get("results", {}).get("options", {})
                hdr_support = options.get("hdrSupport")
                try:
                    report["setOptions"] = set_hdr(session, hdr, hdr_support)
                except ValueError as e:
                    report["rejected"] = str(e)
            else:
                raise ValueError(f"unknown step: {step}")
        finally:
            if settle > 0:
                time.sleep(settle)
            report["closeSession"] = command("camera.closeSession", {"sessionId": session})
    report["healthy_after"] = osc_step.healthy()
    return sanitize_report(report)


def print_plan(step, file_uri, entry_count, hdr):
    count = clamp_entry_count(entry_count)
    settle = osc_step.SETTLE_SECONDS
    print(f"to http://{osc_step.HOST}:{osc_step.PORT}:")
    print("  GET /osc/info (health before)")
    print("  POST /osc/state {}")
    print('  POST /osc/commands/execute {"name": "camera.startSession", "parameters": {}}')
    if step == "list":
        print(f'  after {settle}s: camera.listImages {{"entryCount": {count}, "includeThumb": false}}')
    elif step == "metadata":
        print(f'  after {settle}s: camera.getMetadata {{"fileUri": "{file_uri}"}}')
    elif step == "hdr":
        print(f'  after {settle}s: camera.getOptions {{"sessionId": <id>, "optionNames": ["hdr", "hdrSupport"]}}')
        print(f'  only if "{hdr}" in hdrSupport: camera.setOptions {{"sessionId": <id>, "options": {{"hdr": "{hdr}"}}}}')
    print(f'  after {settle}s (finally): camera.closeSession {{"sessionId": <id>}}')
    print("  GET /osc/info (health after)")


def main(step, send, file_name=osc_step.DEFAULT_FILE, entry_count=DEFAULT_ENTRY_COUNT, hdr=DEFAULT_HDR):
    file_uri = osc_step.file_uri_of(file_name)
    print_plan(step, file_uri, entry_count, hdr)
    if not send:
        print("dry run: nothing sent")
        return 0
    source = probe.local_ip_for(osc_step.HOST)
    if not probe.same_subnet(source, osc_step.HOST):
        print(f"not on the camera network (source {source}); nothing sent")
        return 2
    if not osc_step.healthy():
        print("camera does not answer /osc/info; nothing sent")
        return 3
    report = sanitize_report(run_step(step, file_uri=file_uri, entry_count=entry_count, hdr=hdr))
    out_dir = pathlib.Path(__file__).resolve().parent / "reports"
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"osc-extended-{time.strftime('%Y%m%d-%H%M%S')}.json"
    path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    for key in ("state", "startSession", "listImages", "getMetadata", "getOptions", "setOptions", "closeSession"):
        if key in report:
            r = report[key]
            print(f"{key}: {r.get('status', r.get('error'))}  {r.get('body', '')[:600]}")
    if "rejected" in report:
        print(f"rejected: {report['rejected']}")
    print(f"healthy_before={report.get('healthy_before')} healthy_after={report.get('healthy_after')}")
    print(f"report: {path}")
    return 0 if report.get("healthy_after") and "rejected" not in report else 1


def self_test():
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    seen = []
    hdr_support_value = [["off", "hdr"]]

    class Fake(BaseHTTPRequestHandler):
        def reply(self, code, body):
            data = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            seen.append(("GET", self.path))
            self.reply(200, {
                "manufacturer": "Samsung",
                "model": "GEAR 360",
                "serialNumber": "FAKE-SERIAL-12345",
                "firmwareVersion": "R210GLU0ARB2",
            })

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length) or b"{}")
            seen.append(("POST", self.path, body.get("name"), body.get("parameters")))
            if self.path == "/osc/state":
                return self.reply(200, {"fingerprint": "FP1", "state": {"batteryLevel": 0.8}})
            if self.path != "/osc/commands/execute":
                return self.reply(404, {"error": "not found"})
            name = body.get("name")
            params = body.get("parameters", {})
            if name == "camera.startSession":
                return self.reply(200, {"name": name, "state": "done", "results": {"sessionId": "S1", "timeout": 180}})
            if name == "camera.closeSession":
                assert params.get("sessionId") == "S1"
                return self.reply(200, {"name": name, "state": "done"})
            if name == "camera.listImages":
                return self.reply(200, {
                    "name": name,
                    "state": "done",
                    "results": {
                        "entries": [{"name": "SAM_0306.JPG", "fileUri": "/mnt/mmc/DCIM/100PHOTO/SAM_0306.JPG"}],
                        "totalEntries": 1,
                    },
                })
            if name == "camera.getMetadata":
                return self.reply(200, {
                    "name": name,
                    "state": "done",
                    "results": {"exif": {"Model": "SM-R210"}, "xmp": {"ProjectionType": "equirectangular"}},
                })
            if name == "camera.getOptions":
                assert params.get("sessionId") == "S1"
                assert params.get("optionNames") == ["hdr", "hdrSupport"]
                return self.reply(200, {
                    "name": name,
                    "state": "done",
                    "results": {"options": {"hdr": "off", "hdrSupport": hdr_support_value[0]}},
                })
            if name == "camera.setOptions":
                assert params.get("sessionId") == "S1"
                return self.reply(200, {"name": name, "state": "done"})
            return self.reply(400, {"name": name, "state": "error"})

        def log_message(self, *args):
            pass

    orig_host, orig_port = osc_step.HOST, osc_step.PORT
    server = ThreadingHTTPServer(("127.0.0.1", 0), Fake)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        osc_step.HOST = "127.0.0.1"
        osc_step.PORT = server.server_address[1]
        executed = lambda: [s[2] for s in seen if s[0] == "POST" and s[1] == "/osc/commands/execute"]

        # 1. --step list: opens session, calls camera.listImages, closes session
        seen.clear()
        report = run_step("list", entry_count=10, settle=0)
        assert report["healthy_before"] and report["healthy_after"]
        assert executed() == ["camera.startSession", "camera.listImages", "camera.closeSession"], executed()
        assert report["listImages"]["json"]["results"]["totalEntries"] == 1

        # 2. --step metadata: opens session, calls camera.getMetadata, closes session
        seen.clear()
        report = run_step("metadata", file_uri=osc_step.file_uri_of("SAM_0306.JPG"), settle=0)
        assert report["healthy_before"] and report["healthy_after"]
        assert executed() == ["camera.startSession", "camera.getMetadata", "camera.closeSession"], executed()
        assert report["getMetadata"]["json"]["results"]["xmp"]["ProjectionType"] == "equirectangular"

        # 3a. --step hdr --hdr hdr: queries hdr/hdrSupport, sets hdr, closes session
        seen.clear()
        hdr_support_value[0] = ["off", "hdr"]
        report = run_step("hdr", hdr="hdr", settle=0)
        assert report["healthy_before"] and report["healthy_after"]
        assert executed() == [
            "camera.startSession",
            "camera.getOptions",
            "camera.setOptions",
            "camera.closeSession",
        ], executed()
        assert report["setOptions"]["status"] == 200

        # 3b. --step hdr --hdr hdr when NOT in hdrSupport: rejects and does NOT send camera.setOptions
        seen.clear()
        hdr_support_value[0] = ["off"]
        report = run_step("hdr", hdr="hdr", settle=0)
        assert report["healthy_before"] and report["healthy_after"]
        assert executed() == ["camera.startSession", "camera.getOptions", "camera.closeSession"], executed()
        assert "not in hdrSupport" in report["rejected"]

        # 4. Explicit ValueError rejections for disallowed commands and setOptions keys/values
        for blocked in ("camera.delete", "camera.reset", "camera.takePicture", "camera.getImage"):
            try:
                command(blocked, {})
                raise AssertionError(f"command {blocked} was not rejected")
            except ValueError:
                pass

        for bad_opts in ({"iso": 100}, {"hdr": "auto"}, {"hdr": True}, {"hdr": "hdr", "iso": 100}, {}):
            try:
                command("camera.setOptions", {"sessionId": "S1", "options": bad_opts})
                raise AssertionError(f"setOptions {bad_opts!r} was not rejected")
            except ValueError:
                pass

        try:
            set_hdr("S1", "hdr", ["off"])
            raise AssertionError("set_hdr should reject unsupported value")
        except ValueError:
            pass

        # 5. Serial number stripped from sanitized report dict (including /osc/info and nested dicts)
        info_resp = osc_step.request("GET", "/osc/info")
        assert "FAKE-SERIAL-12345" in info_resp["body"]
        sanitized = sanitize_report({
            "info": info_resp,
            "nested": {"serialNumber": "SECRET-1", "device": {"serial_number": "SECRET-2", "ok": True}},
        })
        dumped = json.dumps(sanitized)
        assert "FAKE-SERIAL-12345" not in dumped
        assert "SECRET-1" not in dumped
        assert "SECRET-2" not in dumped
        assert "serialNumber" not in dumped
        assert sanitized["nested"]["device"]["ok"] is True

        # Entry-count clamping check
        assert clamp_entry_count(0) == 1
        assert clamp_entry_count(999) == 50
        assert clamp_entry_count(10) == 10
    finally:
        osc_step.HOST, osc_step.PORT = orig_host, orig_port
        server.shutdown()
        server.server_close()

    print("self-test ok")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--step", choices=("list", "metadata", "hdr"))
    parser.add_argument("--file", default=osc_step.DEFAULT_FILE, help="file name in /mnt/mmc/DCIM/100PHOTO/")
    parser.add_argument("--entry-count", type=int, default=DEFAULT_ENTRY_COUNT, help="entries to list (1..50)")
    parser.add_argument("--hdr", choices=("off", "hdr"), default=DEFAULT_HDR, help="target HDR option value")
    parser.add_argument("--send", action="store_true")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        sys.exit(0)
    if not args.step:
        parser.error("--step is required unless --self-test")
    sys.exit(main(args.step, args.send, args.file, args.entry_count, args.hdr))
