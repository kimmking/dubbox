#!/usr/bin/env python3
"""Dubbox/1 中立一致性执行器（spec §8，主题 12 / 2026-12-25）。

与语言无关的 conformance runner：只依赖 Python 标准库，内含一个最小 HTTP/2
prior-knowledge 客户端（手写帧层 + literal-no-index 编码 + 完整 HPACK 解码：
静态表 + 动态表（增量索引/驱逐/大小更新）+ RFC 7541 Appendix B Huffman +
接收侧流控记账）。逐条执行 spec/conformance/cases.json 的 28 个规范性用例（0.6），
目标为「任意依据规范实现的服务端」（含 nghttp2/Node 这类默认 Huffman 编码、
强制流控的实现）。用途：主题 12 洁净室验收、第三方实现互认、CI 参考实现冒烟。

范围与限制（诚实声明，GA 编号见 experiments/p12-cleanroom/SPEC-GAPS.md）：
  - 只跑 gRPC binary 形态（Content-Type: application/grpc）；connect / connect_json /
    grpc_web 形态矩阵由实现各自的 GrpcCompat 类测试覆盖（GA-01）。
  - 客户端拒绝类用例（wire_ctrl_char_rejected）在 runner 内断言「检测到控制字符 → 不上线」。
  - 0.6（GA-03）：rate_limited_per_principal 的顶层头与 details.retry_after_ms 必须同值且落在
    1..ceil(1000/limit_qps)（50 qps → 1..20；空桶为 20），不再断言精确 20。
  - 0.6（GA-21）：gRPC 兼容形态（application/grpc）成功与错误响应 :status 恒 200（expect_error 强制断言）。
  - 0.6（GA-23）：idempotent_replay_ok 同键同 payload 第二次调用须带 dubbox-idempotent-replay: true；
    idempotency_conflict 同键不同 payload 返回 DUBBOX_IDEMPOTENCY_CONFLICT(6/409)。
  - 0.5：所有 reject 用例已在 cases.json 携带 endpoint（GA-02 关闭），runner 不再猜测目标路径。

用法：
  python3 runner.py --port 19588 [--bridge-port 19589] [--host 127.0.0.1] [--json out.json]
退出码：0 = 28/28 PASS；1 = 有 FAIL；2 = 连接错误。
"""
import argparse
import json
import pathlib
import socket
import struct
import sys
import time

HERE = pathlib.Path(__file__).parent
CASES = HERE / "cases.json"

PREFACE = b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
MAX_FRAME = 16384
DEFAULT_UNARY = "/dubbox.conformance.v1.Echo/Echo"


def load_golden_message():
    """黄金消息：golden.message_hex 的 68 字节（field1 seq=1 + field2 64 字节 payload）。"""
    return bytes.fromhex(json.loads(CASES.read_text())["golden"]["message_hex"])


def grpc_frame(msg):
    return struct.pack(">BI", 0, len(msg)) + msg


def parse_frames(data):
    """5 字节 gRPC 前缀帧串 → 消息列表（非法前缀/半帧返回 None）。"""
    msgs, off, n = [], 0, len(data)
    while off + 5 <= n:
        if data[off] != 0:
            return None
        ln = struct.unpack(">I", data[off + 1:off + 5])[0]
        if off + 5 + ln > n:
            return None
        msgs.append(data[off + 5:off + 5 + ln])
        off += 5 + ln
    return msgs if off == n else None


# RFC 7541 Appendix B（与 experiments/e2-perf/tools/gen_huffman.py 生成的 Java 表同源，257 项含 EOS）
HUFF_CODES = [
    0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
    0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
    0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
    0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
    0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
    0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
    0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
    0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
    0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
    0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
    0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
    0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
    0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
    0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
    0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
    0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
    0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
    0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
    0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3,
    0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5, 0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef,
    0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde,
    0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0, 0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec,
    0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2, 0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef,
    0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4, 0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1,
    0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1, 0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec,
    0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde, 0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed,
    0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0, 0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2,
    0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9, 0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5,
    0xfffec, 0xfffff3, 0xfffed, 0x1fffe6, 0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3,
    0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef, 0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4,
    0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed, 0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea,
    0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed, 0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee,
    0x3fffffff,
]
HUFF_LENS = [
    13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
    28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
    6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
    5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
    13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
    7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
    15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
    6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
    20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
    24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
    22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
    21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
    26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
    19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
    20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
    26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26,
    30,
]
HUFF_TREE = {(L, C): s for s, (C, L) in enumerate(zip(HUFF_CODES, HUFF_LENS))}


def huffman_decode(data):
    out = bytearray()
    code, ln = 0, 0
    for byte in data:
        for i in range(7, -1, -1):
            code = (code << 1) | ((byte >> i) & 1)
            ln += 1
            sym = HUFF_TREE.get((ln, code))
            if sym is not None:
                if sym == 256:
                    raise ValueError("huffman EOS in string")
                out.append(sym)
                code, ln = 0, 0
    if ln > 7:  # 剩余填充必须全 1 且不足一个符号
        raise ValueError("invalid huffman padding")
    return bytes(out)


STATIC_TABLE = [
    (":authority", ""), (":method", "GET"), (":method", "POST"), (":path", "/"),
    (":path", "/index.html"), (":scheme", "http"), (":scheme", "https"), (":status", "200"),
    (":status", "204"), (":status", "206"), (":status", "304"), (":status", "400"),
    (":status", "404"), (":status", "500"), ("accept-charset", ""), ("accept-encoding", "gzip, deflate"),
    ("accept-language", ""), ("accept-ranges", ""), ("accept", ""), ("access-control-allow-origin", ""),
    ("age", ""), ("allow", ""), ("authorization", ""), ("cache-control", ""),
    ("content-disposition", ""), ("content-encoding", ""), ("content-language", ""),
    ("content-length", ""), ("content-location", ""), ("content-range", ""),
    ("content-type", ""), ("cookie", ""), ("date", ""), ("etag", ""), ("expect", ""),
    ("expires", ""), ("from", ""), ("host", ""), ("if-match", ""), ("if-modified-since", ""),
    ("if-none-match", ""), ("if-range", ""), ("if-unmodified-since", ""), ("last-modified", ""),
    ("link", ""), ("location", ""), ("max-forwards", ""), ("proxy-authenticate", ""),
    ("proxy-authorization", ""), ("range", ""), ("referer", ""), ("refresh", ""),
    ("retry-after", ""), ("server", ""), ("set-cookie", ""), ("strict-transport-security", ""),
    ("transfer-encoding", ""), ("user-agent", ""), ("vary", ""), ("via", ""), ("www-authenticate", ""),
]


class HpackDecoder:
    """完整最小 HPACK 解码（RFC 7541）：静态表 + 动态表 + Huffman。"""

    def __init__(self, max_size=4096):
        self.max_size = max_size
        self.dyn = []  # index 0 = 最新

    @staticmethod
    def _int(data, pos, prefix_bits):
        mask = (1 << prefix_bits) - 1
        val = data[pos] & mask
        pos += 1
        if val < mask:
            return val, pos
        shift = 0
        while True:
            b = data[pos]
            pos += 1
            val += (b & 0x7F) << shift
            if not (b & 0x80):
                return val, pos
            shift += 7

    def _string(self, data, pos):
        huff = bool(data[pos] & 0x80)
        ln, pos = self._int(data, pos, 7)
        raw = data[pos:pos + ln]
        pos += ln
        return pos, huffman_decode(raw).decode() if huff else raw.decode()

    def _lookup(self, idx):
        if idx == 0:
            raise ValueError("HPACK index 0 invalid")
        if idx <= len(STATIC_TABLE):
            return STATIC_TABLE[idx - 1]
        j = idx - len(STATIC_TABLE) - 1
        if 0 <= j < len(self.dyn):
            return self.dyn[j]
        raise ValueError("HPACK index out of range %d" % idx)

    def _insert(self, name, value):
        self.dyn.insert(0, (name, value))
        while self.dyn and sum(len(n) + len(v) + 32 for n, v in self.dyn) > self.max_size:
            self.dyn.pop()

    def decode(self, block):
        headers, pos, n = [], 0, len(block)
        while pos < n:
            b = block[pos]
            if b & 0x80:                                    # indexed field
                idx, pos = self._int(block, pos, 7)
                headers.append(self._lookup(idx))
            elif b & 0xC0 == 0x40:                          # literal w/ incremental indexing
                idx, pos = self._int(block, pos, 6)
                if idx == 0:
                    pos, name = self._string(block, pos)
                else:
                    name = self._lookup(idx)[0]
                pos, value = self._string(block, pos)
                self._insert(name, value)
                headers.append((name, value))
            elif b & 0xE0 == 0x20:                          # dynamic table size update
                self.max_size, pos = self._int(block, pos, 5)
                self.dyn.clear()
            else:                                           # literal without / never indexed
                idx, pos = self._int(block, pos, 4)
                if idx == 0:
                    pos, name = self._string(block, pos)
                else:
                    name = self._lookup(idx)[0]
                pos, value = self._string(block, pos)
                headers.append((name, value))
        return headers


class H2Conn:
    def __init__(self, host, port, timeout=10.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.buf = b""
        self.next_sid = 1
        self.streams = {}  # sid -> {"headers": [...], "data": bytes, "end": bool, "rst": int|None}
        self.goaway = None
        self.decoder = HpackDecoder()
        # 接收侧流控记账：流窗口是每流独立的（RFC 9113 §5.3.1）+ 连接级窗口全局
        self.peer_stream_initial = 65535
        self.stream_windows = {}
        self.peer_conn_window = 65535
        self.sock.sendall(PREFACE)
        self._frame(0x04, 0x00, 0, b"")                                   # 空 SETTINGS
        self._frame(0x04, 0x00, 0, struct.pack(">HI", 0x04, 16 << 20))    # 我方 INITIAL_WINDOW_SIZE=16 MiB（id 2B + value 4B）
        self._frame(0x08, 0x00, 0, struct.pack(">I", (16 << 20) - (1 << 20)))  # 连接窗口补齐
        self._handshake_settings()

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass

    # ---- 帧层 ----
    def _frame(self, ftype, flags, sid, payload):
        self.sock.sendall(struct.pack(">I", len(payload))[1:] + bytes([ftype, flags])
                          + struct.pack(">I", sid) + payload)

    def _read_exact(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("server closed connection")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def _read_frame(self):
        head = self._read_exact(9)
        ln = int.from_bytes(head[0:3], "big")
        return head[3], head[4], int.from_bytes(head[5:9], "big") & 0x7FFFFFFF, self._read_exact(ln)

    def _handle_settings(self, payload):
        for off in range(0, len(payload) - 5, 6):
            sid_field = struct.unpack(">H", payload[off:off + 2])[0]
            val = struct.unpack(">I", payload[off + 2:off + 6])[0]
            if sid_field == 0x04:  # SETTINGS_INITIAL_WINDOW_SIZE：增量作用于所有已打开流（RFC 9113 §6.9.2）
                delta = val - self.peer_stream_initial
                self.peer_stream_initial = val
                for w in self.stream_windows.values():
                    w += delta

    def _handshake_settings(self):
        while True:
            ftype, flags, _, payload = self._read_frame()
            if ftype == 0x04:
                if (flags & 0x01) == 0:
                    self._frame(0x04, 0x01, 0, b"")
                    self._handle_settings(payload)
                return

    @staticmethod
    def _lit(name, value):
        n, v = name.encode(), value.encode()
        return (b"\x00" + H2Conn._len(n) + n + H2Conn._len(v) + v)

    @staticmethod
    def _len(b):
        """HPACK 字符串长度（7 位前缀变长整数，RFC 7541 §5.2）。"""
        ln = len(b)
        if ln < 127:
            return bytes([ln])
        out = bytearray([127])
        ln -= 127
        while ln >= 128:
            out.append((ln & 0x7F) | 0x80)
            ln >>= 7
        out.append(ln)
        return bytes(out)

    # ---- 流操作 ----
    def open_stream(self, path, headers, content_type="application/grpc", end_stream=False):
        sid = self.next_sid
        self.next_sid += 2
        self.stream_windows[sid] = self.peer_stream_initial  # 新流从 INITIAL_WINDOW_SIZE 起算
        block = b"".join([
            self._lit(":method", "POST"),
            self._lit(":scheme", "http"),
            self._lit(":path", path),
            self._lit(":authority", "localhost"),
            self._lit("content-type", content_type),
            self._lit("te", "trailers"),
        ] + [self._lit(k, v) for k, v in sorted(headers.items())])
        self.streams[sid] = {"headers": [], "data": b"", "end": False, "rst": None}
        self._frame(0x01, 0x04 | (0x01 if end_stream else 0x00), sid, block)
        return sid

    def send_message(self, sid, msg, end_stream=False):
        self.send_data(sid, grpc_frame(msg), end_stream)

    def send_data(self, sid, data, end_stream=False):
        """按对端流级/连接级窗口分帧发送；窗口耗尽时泵帧等待 WINDOW_UPDATE；
        流已被对端结束/重置或收到 GOAWAY 时停止发送（如 message_too_large 早期拒绝）。"""
        off = 0
        while off < len(data):
            st = self.streams.get(sid)
            if (st and (st["end"] or st["rst"] is not None)) or self.goaway is not None:
                return
            sw = self.stream_windows.get(sid, 0)
            take = int(min(MAX_FRAME, len(data) - off, sw, self.peer_conn_window))
            if take <= 0:
                self.pump_for_window(sid, 5.0)
                continue
            chunk = data[off:off + take]
            fin = end_stream and off + take >= len(data)
            self._frame(0x00, 0x01 if fin else 0x00, sid, chunk)
            self.stream_windows[sid] -= take
            self.peer_conn_window -= take
            off += take
        if end_stream and len(data) == 0:
            self._frame(0x00, 0x01, sid, b"")

    def send_rst(self, sid, code=0x08):
        self._frame(0x03, 0x00, sid, struct.pack(">I", code))

    def pump_for_window(self, sid, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.stream_windows.get(sid, 0) > 0 and self.peer_conn_window > 0:
                return
            self._read_and_process(deadline)

    def wait_stream(self, sid, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            st = self.streams[sid]
            if st["end"] or st["rst"] is not None or self.goaway is not None:
                return
            self._read_and_process(deadline)

    def wait_pred(self, pred, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if pred():
                return True
            self._read_and_process(deadline)
        return pred()

    def _read_and_process(self, deadline):
        remain = deadline - time.monotonic()
        if remain <= 0:
            return
        self.sock.settimeout(remain)
        try:
            ftype, flags, sid, payload = self._read_frame()
        except (socket.timeout, TimeoutError):
            return
        except OSError:
            return
        st = self.streams.get(sid)
        if ftype == 0x01:
            if st is not None:
                st["headers"].extend(self.decoder.decode(payload))
                if flags & 0x01:
                    st["end"] = True
        elif ftype == 0x00:
            if st is not None:
                st["data"] += payload
        elif ftype == 0x03:
            if st is not None:
                st["rst"] = int.from_bytes(payload, "big")
        elif ftype == 0x07:
            self.goaway = (int.from_bytes(payload[0:4], "big"), int.from_bytes(payload[4:8], "big"))
        elif ftype == 0x06 and (flags & 0x01) == 0:
            self._frame(0x06, 0x01, 0, payload)
        elif ftype == 0x04 and (flags & 0x01) == 0:
            self._frame(0x04, 0x01, 0, b"")
            self._handle_settings(payload)
        elif ftype == 0x08:
            inc = struct.unpack(">I", payload)[0] & 0x7FFFFFFF
            if sid == 0:
                self.peer_conn_window += inc
            elif sid in self.stream_windows:
                self.stream_windows[sid] += inc

    # ---- 断言辅助 ----
    def dict_of(self, sid):
        d = {}
        for k, v in self.streams[sid]["headers"]:
            d.setdefault(k, v)
        return d

    def messages_of(self, sid):
        return parse_frames(self.streams[sid]["data"])

    def grpc_status(self, sid):
        return self.dict_of(sid).get("grpc-status")

    def dubbox_code(self, sid):
        return self.dict_of(sid).get("dubbox-error-code")

    def error_details(self, sid):
        prefix = "dubbox-error-details-"
        return {k[len(prefix):]: v for k, v in self.streams[sid]["headers"] if k.startswith(prefix)}


# ---------------- 用例执行 ----------------

def expect_error(conn, sid, exp):
    """按 expected_error 断言 trailers-only 错误（gRPC 形态承载位置 spec §4.4）。"""
    d = conn.dict_of(sid)
    problems = []
    if d.get(":status") != "200":
        problems.append(":status=%s want 200 (GA-21)" % d.get(":status"))
    if d.get("grpc-status") != str(exp["grpc_code"]):
        problems.append("grpc-status=%s want %s" % (d.get("grpc-status"), exp["grpc_code"]))
    if d.get("dubbox-error-code") != exp["code"]:
        problems.append("code=%s want %s" % (d.get("dubbox-error-code"), exp["code"]))
    if "retryable" in exp and d.get("dubbox-error-retryable") != str(exp["retryable"]).lower():
        problems.append("retryable=%s" % d.get("dubbox-error-retryable"))
    for k, v in (exp.get("details") or {}).items():
        got = conn.error_details(sid).get(k)
        if got != v:
            problems.append("details.%s=%s want %s" % (k, got, v))
    return problems


def stream_stats(conn, headers, path):
    sid = conn.open_stream(path, headers)
    conn.send_message(sid, b"", end_stream=True)
    conn.wait_stream(sid, 5)
    data = conn.streams[sid]["data"]
    msgs = parse_frames(data)
    text = (msgs[0] if msgs else data)
    try:
        text = text.decode()
    except UnicodeDecodeError:
        return {}
    return dict(p.split("=", 1) for p in text.strip().split(";") if "=" in p)


def run_case(conn, bridge, case, golden):
    cid, kind = case["id"], case["kind"]
    req = case["request"]
    headers = dict(req.get("headers") or {})
    exp = case.get("expect") or {}
    err = case.get("expected_error") or {}

    if kind == "accept":
        problems = []
        sid = conn.open_stream(req["path"], headers)
        conn.send_message(sid, golden, end_stream=True)
        conn.wait_stream(sid, 10)
        if conn.dict_of(sid).get(":status") != "200":
            problems.append(":status=%s want 200 (GA-21)" % conn.dict_of(sid).get(":status"))
        if conn.grpc_status(sid) != "0":
            problems.append("grpc-status=%s" % conn.grpc_status(sid))
        if conn.messages_of(sid) != [golden]:
            problems.append("echo mismatch")
        if cid == "unary_create_idempotent":
            sid = conn.open_stream(req["path"], headers)
            conn.send_message(sid, golden, end_stream=True)
            conn.wait_stream(sid, 10)
            if conn.messages_of(sid) != [golden]:
                problems.append("replay echo mismatch")
        if cid == "idempotent_replay_ok":
            if conn.dict_of(sid).get("dubbox-idempotent-replay") == "true":
                problems.append("first call must not carry dubbox-idempotent-replay")
            sid2 = conn.open_stream(req["path"], headers)
            conn.send_message(sid2, golden, end_stream=True)
            conn.wait_stream(sid2, 10)
            if conn.grpc_status(sid2) != "0":
                problems.append("replay grpc-status=%s" % conn.grpc_status(sid2))
            if conn.messages_of(sid2) != [golden]:
                problems.append("replay echo mismatch")
            if conn.dict_of(sid2).get("dubbox-idempotent-replay") != "true":
                problems.append("replay missing dubbox-idempotent-replay: true")
        return problems

    if kind == "accept_bridge":
        if bridge is None:
            return ["bridge port not provided"]
        problems = []
        sid = bridge.open_stream(req["path"], {})
        bridge.send_message(sid, golden, end_stream=True)
        bridge.wait_stream(sid, 10)
        if bridge.grpc_status(sid) != "0":
            problems.append("bridge grpc-status=%s" % bridge.grpc_status(sid))
        if bridge.messages_of(sid) != [golden]:
            problems.append("bridge echo mismatch")
        sid = conn.open_stream(DEFAULT_UNARY, {})  # 原生端点必须拒绝缺信封（spec §7）
        conn.send_message(sid, golden, end_stream=True)
        conn.wait_stream(sid, 10)
        if conn.grpc_status(sid) == "0":
            problems.append("native endpoint accepted missing envelope")
        return problems

    if kind == "client_reject":
        bad = {k: v for k, v in headers.items() if any(ch in v for ch in "\r\n\x00")}
        if not bad:
            return ["fixture has no control-char header?"]
        return []  # runner 检测到控制字符 → 拒绝编码发送，即通过

    if kind == "reject":
        path = req.get("endpoint") or DEFAULT_UNARY
        problems = []
        if cid == "message_too_large":
            body = b"\x00" * req["body_bytes"]
            sid = conn.open_stream(path, headers)
            conn.send_data(sid, body, end_stream=True)
            conn.wait_stream(sid, 30)
        elif cid == "rate_limited_per_principal":
            saw = None
            for _ in range(req.get("prime_calls", 55)):
                sid = conn.open_stream(path, headers)
                conn.send_message(sid, golden, end_stream=True)
                conn.wait_stream(sid, 10)
                if conn.grpc_status(sid) == "8" and conn.dubbox_code(sid) == err.get("code"):
                    saw = sid
                    break
            if saw is None:
                return ["no DUBBOX_RATE_LIMITED after %d calls" % req.get("prime_calls", 55)]
            relaxed = dict(err)
            relaxed["details"] = {k: v for k, v in (err.get("details") or {}).items()
                                  if k != "retry_after_ms"}
            problems = expect_error(conn, saw, relaxed)
            got = conn.dict_of(saw).get("dubbox-error-retry-after-ms")
            det = conn.error_details(saw).get("retry_after_ms")
            try:
                ok_range = got is not None and det is not None and int(got) == int(det) and 1 <= int(got) <= 20
            except ValueError:
                ok_range = False
            if not ok_range:
                problems.append("retry_after_ms header=%s details=%s want equal in 1..20 (GA-03)" % (got, det))
            return problems
        elif cid == "idempotency_conflict":
            sid = conn.open_stream(path, headers)
            conn.send_message(sid, golden, end_stream=True)
            conn.wait_stream(sid, 10)
            if conn.grpc_status(sid) != "0":
                problems.append("first call expected ok got %s" % conn.grpc_status(sid))
            sid2 = conn.open_stream(path, headers)
            conn.send_message(sid2, b"\x08\x02\x12\x00", end_stream=True)
            conn.wait_stream(sid2, 10)
            if not conn.streams[sid2]["end"]:
                problems.append("conflict stream not ended")
            problems += expect_error(conn, sid2, err)
            return problems
        elif cid == "budget_calls_exhausted":
            before = (err.get("repeat") or {}).get("successes_before", 3)
            for i in range(req.get("repeat_calls", 4)):
                sid = conn.open_stream(path, headers)
                conn.send_message(sid, golden, end_stream=True)
                conn.wait_stream(sid, 10)
                if i < before and conn.grpc_status(sid) != "0":
                    problems.append("call %d expected ok got %s" % (i + 1, conn.grpc_status(sid)))
                if i == before:
                    problems += expect_error(conn, sid, err)
            return problems
        else:
            sid = conn.open_stream(path, headers)
            conn.send_message(sid, golden, end_stream=True)
            conn.wait_stream(sid, 10)
        if not conn.streams[sid]["end"]:
            problems.append("stream not ended")
        problems += expect_error(conn, sid, err)
        return problems

    if kind == "accept_stream":
        path = req["path"]
        if cid == "server_stream_ok":
            sid = conn.open_stream(path, headers)
            conn.send_message(sid, golden, end_stream=True)
            conn.wait_stream(sid, 10)
            msgs = conn.messages_of(sid)
            problems = []
            if conn.grpc_status(sid) != "0":
                problems.append("grpc-status=%s" % conn.grpc_status(sid))
            if not msgs or len(msgs) < exp.get("min_messages", 3):
                problems.append("messages=%s want >=%s" % (len(msgs or []), exp.get("min_messages", 3)))
            elif any(m != golden for m in msgs):
                problems.append("stream messages not echo")
            return problems
        if cid == "bidi_chat_ok":
            sid = conn.open_stream(path, headers)
            for i in range(3):
                conn.send_message(sid, struct.pack(">I", i) + b"chat")
            conn.send_data(sid, b"", end_stream=True)  # 半关闭（空 DATA + END_STREAM）
            conn.wait_stream(sid, 10)
            msgs = conn.messages_of(sid)
            problems = []
            if conn.grpc_status(sid) != "0":
                problems.append("grpc-status=%s" % conn.grpc_status(sid))
            if len(msgs or []) != 3:
                problems.append("echoed %s want 3" % (len(msgs or [])))
            return problems
        if cid == "client_stream_ok":
            sid = conn.open_stream(path, headers)
            total = 0
            for i in range(3):
                m = bytes([i]) * (10 + i)
                total += len(m)
                conn.send_message(sid, m, end_stream=(i == 2))
            conn.wait_stream(sid, 10)
            msgs = conn.messages_of(sid)
            problems = []
            if conn.grpc_status(sid) != "0":
                problems.append("grpc-status=%s" % conn.grpc_status(sid))
            if not msgs:
                problems.append("no summary message")
            elif b"count=3;bytes=%d" % total not in msgs[0]:
                problems.append("summary=%r want count=3;bytes=%d" % (msgs[0][:40], total))
            return problems
        if cid == "full_duplex_ok":
            sid = conn.open_stream(path, headers)
            problems = []
            for i in range(3):
                m = struct.pack(">I", i) + b"duplex"
                conn.send_message(sid, m)  # 不半关闭，验证增量交错
                ok = conn.wait_pred(lambda: (conn.messages_of(sid) or [None] * 0)[i:i + 1] == [m], 3)
                if not ok:
                    return ["incremental echo %d not received before half-close" % i]
            conn.send_data(sid, b"", end_stream=True)
            conn.wait_stream(sid, 5)
            return [] if conn.grpc_status(sid) == "0" else ["final grpc-status=%s" % conn.grpc_status(sid)]
        if cid == "cancel_stream_ok":
            stats_path = req.get("stats_endpoint", "/dubbox.conformance.v1.Echo/StreamStats")
            base = stream_stats(conn, headers, stats_path)
            sid = conn.open_stream(path, headers)
            conn.send_message(sid, b"", end_stream=False)
            time.sleep(0.3)
            t0 = time.monotonic()
            conn.send_rst(sid, 0x08)  # CANCEL
            budget = (exp.get("release_ms", 100) / 1000.0) + 1.5

            def released():
                cur = stream_stats(conn, headers, stats_path)
                return bool(cur) and int(cur.get("active", "1")) <= int(base.get("active", "0")) \
                    and int(cur.get("cancelled", "0")) >= int(base.get("cancelled", "0")) + 1

            if conn.wait_pred(released, budget):
                return []
            return ["stream not released after RST_STREAM within %.1fs" % budget]
        if cid == "deadline_stream_ok":
            h = dict(headers)
            h["grpc-timeout"] = req.get("grpc_timeout", "200m")
            sid = conn.open_stream(path, h)
            conn.send_message(sid, b"", end_stream=True)
            t0 = time.monotonic()
            conn.wait_stream(sid, 10)
            d = conn.dict_of(sid)
            problems = []
            if d.get("grpc-status") != "4":
                problems.append("grpc-status=%s want 4" % d.get("grpc-status"))
            took = (time.monotonic() - t0) * 1000
            if took < exp.get("timeout_ms", 200) * 0.5:
                problems.append("fired too early %.0fms" % took)
            return problems
        return ["unhandled accept_stream case %s" % cid]
    return ["unhandled kind %s" % kind]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, required=True)
    ap.add_argument("--bridge-port", type=int, default=0)
    ap.add_argument("--json", default="")
    args = ap.parse_args()

    cases = json.loads(CASES.read_text())["cases"]
    golden = load_golden_message()
    try:
        conn = H2Conn(args.host, args.port)
    except OSError as e:
        print("connect native :%d failed: %s" % (args.port, e))
        return 2
    bridge = None
    if args.bridge_port:
        try:
            bridge = H2Conn(args.host, args.bridge_port)
        except OSError as e:
            print("connect bridge :%d failed: %s" % (args.bridge_port, e))
            return 2

    results, fails = [], 0
    for case in cases:
        try:
            problems = run_case(conn, bridge, case, golden)
        except Exception as e:
            problems = ["runner exception: %r" % e]
        ok = not problems
        fails += 0 if ok else 1
        detail = "; ".join(problems) or "ok"
        results.append({"id": case["id"], "pass": ok, "detail": detail})
        print("%-32s %-5s %s" % (case["id"], "PASS" if ok else "FAIL", detail), flush=True)

    if args.json:
        summary = {"pass": len(results) - fails, "fail": fails, "total": len(results), "results": results}
        pathlib.Path(args.json).write_text(json.dumps(summary, ensure_ascii=False, indent=1) + "\n")
    print("-" * 60)
    print("conformance runner: %d/%d PASS" % (len(results) - fails, len(results)))
    conn.close()
    if bridge:
        bridge.close()
    return 0 if fails == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
