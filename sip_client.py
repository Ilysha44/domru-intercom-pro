import hashlib
import random
import re
import socket
import string
import sys
import threading
import time
from typing import Callable, Dict, Optional, Tuple


def _rand_str(n: int = 12) -> str:
    return "".join(random.choices(string.ascii_lowercase + string.digits, k=n))


def _md5(s: str) -> str:
    return hashlib.md5(s.encode("utf-8")).hexdigest()


def _parse_headers(raw_msg: str) -> Tuple[str, Dict[str, str], list]:
    lines = raw_msg.split("\r\n")
    first = lines[0] if lines else ""
    headers: Dict[str, str] = {}
    vias = []
    for line in lines[1:]:
        if not line:
            break
        if ":" in line:
            k, v = line.split(":", 1)
            kl = k.strip().lower()
            vv = v.strip()
            if kl in ("via", "v"):
                vias.append(vv)
            elif kl not in headers:
                headers[kl] = vv
    return first, headers, vias


class DomruSipListener:
    """
    Hardened persistent TCP SIP client for sub-second (~100ms) incoming call
    detection and instant CANCEL/BYE hangup detection on Dom.ru intercoms.

    Features:
      - Windows TCP SO_KEEPALIVE + TCP_NODELAY (instant packet flush)
      - 8-second REGISTER 200 OK ACK watchdog (kills half-open/zombie NAT sockets immediately!)
      - PC sleep/hibernate wall-clock jump detector (instant reconnect after wake!)
      - RFC 5626 NAT Contact learning from server Via (received= / rport=)
      - Automatic server Expires parsing (re-registers at 55% of granted lease)
    """

    def __init__(
        self,
        acc_id: str,
        realm: str,
        login: str,
        password: str,
        on_ring_start: Callable[[str, str], None],
        on_ring_end: Callable[[str, str], None],
        on_status_change: Optional[Callable[[str, bool], None]] = None,
        on_auth_failed: Optional[Callable[[str], None]] = None,
    ):
        self.acc_id = acc_id
        self.realm = realm
        self.login = login
        self.password = password
        self.on_ring_start = on_ring_start
        self.on_ring_end = on_ring_end
        self.on_status_change = on_status_change
        self.on_auth_failed = on_auth_failed

        self._running = False
        self._registered = False
        self._sock: Optional[socket.socket] = None
        self._send_lock = threading.Lock()
        self._thread: Optional[threading.Thread] = None

        self._reg_call_id = _rand_str(18)
        self._reg_tag = _rand_str(10)
        self._reg_cseq = 1
        self._local_ip = "0.0.0.0"
        self._local_port = 5060
        self._contact_ip = "0.0.0.0"
        self._contact_port = 5060

        # Watchdog & lease state (monotonic seconds)
        self._reg_pending_since = 0.0
        self._last_reg_ok = 0.0
        self._reg_interval = 55.0
        self._auth_challenge_count = 0
        self._force_reconnect = False

        # Active incoming INVITE metadata so we can send 486 Busy when user opens door
        self._active_invite: Optional[Dict[str, object]] = None

    @property
    def is_registered(self) -> bool:
        return self._registered

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._running = False
        self._set_registered(False)
        self._close_socket()

    def reconnect_now(self) -> None:
        """Force immediate TCP reconnect & re-REGISTER."""
        self._force_reconnect = True
        self._close_socket()

    def decline_active_call(self) -> None:
        """Immediately terminate ringing SIP INVITE (e.g. when user opens door or dismisses)."""
        inv = self._active_invite
        self._active_invite = None
        if not inv:
            return
        try:
            resp = self._build_response(
                "486 Busy Here",
                inv["vias"],
                inv["from"],
                inv["to_tagged"],
                inv["call_id"],
                inv["cseq"],
            )
            self._send(resp)
        except Exception:
            pass

    def _set_registered(self, ok: bool) -> None:
        if self._registered != ok:
            self._registered = ok
            if self.on_status_change:
                try:
                    self.on_status_change(self.acc_id, ok)
                except Exception:
                    pass

    def _close_socket(self) -> None:
        s = self._sock
        self._sock = None
        if s:
            try:
                s.close()
            except Exception:
                pass

    def _send(self, data: bytes) -> None:
        with self._send_lock:
            if self._sock:
                self._sock.sendall(data)

    def _contact_uri(self) -> str:
        ip = self._contact_ip if self._contact_ip and self._contact_ip != "0.0.0.0" else self._local_ip
        port = self._contact_port if self._contact_port else self._local_port
        return f"<sip:{self.login}@{ip}:{port};transport=tcp>"

    def _build_register(self, cseq: int, auth_hdr: str = "", expires: int = 120) -> bytes:
        branch = "z9hG4bK" + _rand_str(12)
        lines = [
            f"REGISTER sip:{self.realm} SIP/2.0",
            f"Via: SIP/2.0/TCP {self._local_ip}:{self._local_port};rport;branch={branch}",
            "Max-Forwards: 70",
            f"From: <sip:{self.login}@{self.realm}>;tag={self._reg_tag}",
            f"To: <sip:{self.login}@{self.realm}>",
            f"Call-ID: {self._reg_call_id}",
            f"CSeq: {cseq} REGISTER",
            f"Contact: {self._contact_uri()}",
            f"Expires: {expires}",
            "User-Agent: DomruIntercomPro/2.3",
        ]
        if auth_hdr:
            lines.append(auth_hdr)
        lines.append("Content-Length: 0")
        return ("\r\n".join(lines) + "\r\n\r\n").encode("utf-8")

    def _build_digest_auth(self, challenge_hdr: str, method: str, uri: str) -> str:
        m_realm = re.search(r'realm="([^"]+)"', challenge_hdr)
        m_nonce = re.search(r'nonce="([^"]+)"', challenge_hdr)
        m_qop = re.search(r'qop="([^"]+)"', challenge_hdr)
        r_realm = m_realm.group(1) if m_realm else self.realm
        nonce = m_nonce.group(1) if m_nonce else ""
        ha1 = _md5(f"{self.login}:{r_realm}:{self.password}")
        ha2 = _md5(f"{method}:{uri}")
        if m_qop and "auth" in m_qop.group(1):
            nc = "00000001"
            cnonce = _rand_str(10)
            resp = _md5(f"{ha1}:{nonce}:{nc}:{cnonce}:auth:{ha2}")
            return (
                f'Authorization: Digest username="{self.login}", realm="{r_realm}", '
                f'nonce="{nonce}", uri="{uri}", response="{resp}", '
                f'algorithm=MD5, qop=auth, nc={nc}, cnonce="{cnonce}"'
            )
        resp = _md5(f"{ha1}:{nonce}:{ha2}")
        return (
            f'Authorization: Digest username="{self.login}", realm="{r_realm}", '
            f'nonce="{nonce}", uri="{uri}", response="{resp}", algorithm=MD5'
        )

    def _build_response(
        self,
        status: str,
        vias: list,
        from_hdr: str,
        to_hdr: str,
        call_id: str,
        cseq: str,
        contact: bool = False,
    ) -> bytes:
        lines = [f"SIP/2.0 {status}"]
        for v in vias:
            lines.append(f"Via: {v}")
        lines.append(f"From: {from_hdr}")
        lines.append(f"To: {to_hdr}")
        lines.append(f"Call-ID: {call_id}")
        lines.append(f"CSeq: {cseq}")
        if contact:
            lines.append(f"Contact: {self._contact_uri()}")
        lines.append("User-Agent: DomruIntercomPro/2.3")
        lines.append("Content-Length: 0")
        return ("\r\n".join(lines) + "\r\n\r\n").encode("utf-8")

    def _extract_messages(self, buf: bytes) -> Tuple[list, bytes]:
        msgs = []
        while True:
            while buf.startswith(b"\r\n"):
                buf = buf[2:]
            sep = buf.find(b"\r\n\r\n")
            if sep == -1:
                break
            head_bytes = buf[:sep]
            head_str = head_bytes.decode("utf-8", "ignore")
            m_cl = re.search(r"(?i)^(?:content-length|l)\s*:\s*(\d+)", head_str, re.M)
            cl = int(m_cl.group(1)) if m_cl else 0
            total = sep + 4 + cl
            if len(buf) < total:
                break
            msgs.append(head_str)
            buf = buf[total:]
        return msgs, buf

    def _learn_nat_from_via(self, vias: list) -> None:
        if not vias:
            return
        v0 = vias[0]
        m_ip = re.search(r";received=([0-9a-fA-F\.:]+)", v0)
        m_rp = re.search(r";rport=(\d+)", v0)
        if m_ip:
            self._contact_ip = m_ip.group(1)
        if m_rp:
            try:
                p = int(m_rp.group(1))
                if 1 <= p <= 65535:
                    self._contact_port = p
            except ValueError:
                pass

    def _parse_server_expires(self, headers: Dict[str, str]) -> None:
        exp_val = 0
        c_hdr = headers.get("contact") or headers.get("m") or ""
        m_ce = re.search(r"expires=(\d+)", c_hdr, re.I)
        if m_ce:
            exp_val = int(m_ce.group(1))
        elif headers.get("expires", "").isdigit():
            exp_val = int(headers["expires"])
        if exp_val >= 20:
            # Refresh well before expiry (55% of lease, clamped 20..55s)
            self._reg_interval = max(20.0, min(exp_val * 0.55, 55.0))

    def _handle_message(self, raw_msg: str) -> None:
        first, headers, vias = _parse_headers(raw_msg)
        if not first:
            return

        # Responses to our REGISTER
        if first.startswith("SIP/2.0 "):
            self._learn_nat_from_via(vias)
            parts = first.split()
            code = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
            cseq = headers.get("cseq", "")
            if "REGISTER" in cseq:
                if code in (401, 407):
                    self._auth_challenge_count += 1
                    if self._auth_challenge_count > 3:
                        # Stale credentials: trigger reconnect/reprovision
                        self._force_reconnect = True
                        if self.on_auth_failed:
                            try:
                                self.on_auth_failed(self.acc_id)
                            except Exception:
                                pass
                        return
                    chal = headers.get("www-authenticate") or headers.get("proxy-authenticate") or ""
                    self._reg_cseq += 1
                    auth = self._build_digest_auth(chal, "REGISTER", f"sip:{self.realm}")
                    self._reg_pending_since = time.monotonic()
                    self._send(self._build_register(self._reg_cseq, auth_hdr=auth))
                elif code == 200:
                    self._auth_challenge_count = 0
                    self._reg_pending_since = 0.0
                    self._last_reg_ok = time.monotonic()
                    self._parse_server_expires(headers)
                    self._set_registered(True)
                elif code in (403, 404):
                    self._set_registered(False)
                    self._force_reconnect = True
                    if self.on_auth_failed:
                        try:
                            self.on_auth_failed(self.acc_id)
                        except Exception:
                            pass
            return

        # Incoming Requests from Dom.ru SIP server
        method = first.split()[0].upper()
        from_h = headers.get("from") or headers.get("f") or ""
        to_h = headers.get("to") or headers.get("t") or ""
        call_id = headers.get("call-id") or headers.get("i") or ""
        cseq = headers.get("cseq") or ""

        if method == "INVITE":
            to_tagged = to_h if ";tag=" in to_h.lower() else f"{to_h};tag={_rand_str(8)}"
            self._send(self._build_response("100 Trying", vias, from_h, to_h, call_id, cseq))
            self._send(self._build_response("180 Ringing", vias, from_h, to_tagged, call_id, cseq, contact=True))

            prev = self._active_invite
            self._active_invite = {
                "call_id": call_id,
                "vias": vias,
                "from": from_h,
                "to_tagged": to_tagged,
                "cseq": cseq,
            }
            if not prev or prev.get("call_id") != call_id:
                try:
                    self.on_ring_start(self.acc_id, call_id)
                except Exception:
                    pass

        elif method == "CANCEL":
            to_tagged = to_h if ";tag=" in to_h.lower() else f"{to_h};tag={_rand_str(8)}"
            self._send(self._build_response("200 OK", vias, from_h, to_tagged, call_id, cseq))
            inv = self._active_invite
            if inv and inv.get("call_id") == call_id:
                self._send(
                    self._build_response(
                        "487 Request Terminated",
                        inv["vias"],
                        inv["from"],
                        inv["to_tagged"],
                        call_id,
                        inv["cseq"],
                    )
                )
                self._active_invite = None
            try:
                self.on_ring_end(self.acc_id, call_id)
            except Exception:
                pass

        elif method == "BYE":
            self._send(self._build_response("200 OK", vias, from_h, to_h, call_id, cseq))
            if self._active_invite and self._active_invite.get("call_id") == call_id:
                self._active_invite = None
            try:
                self.on_ring_end(self.acc_id, call_id)
            except Exception:
                pass

        elif method == "OPTIONS":
            self._send(self._build_response("200 OK", vias, from_h, to_h, call_id, cseq, contact=True))

    def _enable_tcp_keepalive(self, s: socket.socket) -> None:
        try:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass
        try:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            if sys.platform == "win32" and hasattr(socket, "SIO_KEEPALIVE_VALS"):
                # Probe dead TCP NAT sessions every 20s (retry every 5s)
                s.ioctl(socket.SIO_KEEPALIVE_VALS, (1, 20000, 5000))
        except Exception:
            pass

    def _run_loop(self) -> None:
        backoff = 1.5
        while self._running:
            self._force_reconnect = False
            try:
                ip = socket.gethostbyname(self.realm)
                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                s.settimeout(5.0)
                s.connect((ip, 5060))
                self._enable_tcp_keepalive(s)
                self._local_ip, self._local_port = s.getsockname()
                self._contact_ip, self._contact_port = self._local_ip, self._local_port
                s.settimeout(1.5)
                self._sock = s
                backoff = 1.5

                self._reg_call_id = _rand_str(18)
                self._reg_cseq = 1
                self._auth_challenge_count = 0
                self._reg_interval = 55.0
                now_m = time.monotonic()
                self._reg_pending_since = now_m
                self._last_reg_ok = 0.0
                self._send(self._build_register(self._reg_cseq))
                last_reg = now_m
                last_ka = now_m
                prev_wall = time.time()
                prev_mono = now_m
                buf = b""

                while self._running and not self._force_reconnect:
                    now_m = time.monotonic()
                    now_w = time.time()

                    # 1) Detect PC sleep / hibernate resume (wall clock jumped > 12s ahead of monotonic tick!)
                    wall_delta = now_w - prev_wall
                    mono_delta = now_m - prev_mono
                    prev_wall = now_w
                    prev_mono = now_m
                    if wall_delta > 12.0 or abs(wall_delta - mono_delta) > 10.0:
                        # TCP socket from before Windows sleep is dead — reconnect immediately!
                        break

                    # 2) REGISTER 200 OK ACK watchdog: if server didn't reply in 8s, TCP is a zombie!
                    if self._reg_pending_since > 0.0 and (now_m - self._reg_pending_since) > 8.0:
                        break

                    # 3) Periodic re-REGISTER (at 55% of server lease, max 55s)
                    if (now_m - last_reg) >= self._reg_interval:
                        self._reg_cseq += 1
                        self._auth_challenge_count = 0
                        self._reg_pending_since = now_m
                        self._send(self._build_register(self._reg_cseq))
                        last_reg = now_m
                    elif (now_m - last_ka) >= 20.0:
                        self._send(b"\r\n\r\n")
                        last_ka = now_m

                    try:
                        chunk = s.recv(8192)
                        if not chunk:
                            break
                        buf += chunk
                        msgs, buf = self._extract_messages(buf)
                        for m in msgs:
                            self._handle_message(m)
                    except socket.timeout:
                        continue
            except Exception:
                pass
            finally:
                self._set_registered(False)
                self._close_socket()

            if self._running:
                time.sleep(min(backoff, 15.0))
                backoff = min(backoff * 1.5, 15.0)
