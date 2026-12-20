package com.ilysha44.domruintercom;

import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java persistent TCP SIP client for Dom.ru intercoms.
 * Hardened against auth storms, stale TCP zombies, clock jumps, and duplicate INVITE re-ringing.
 */
public final class DomruSipClient {
    public interface Listener {
        void onSipStatus(boolean registered);
        void onRingStart(String callId);
        void onRingEnd(String callId);
        void onAuthFailed();
    }

    private static final String CHARS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RNG = new SecureRandom();
    private static final int MAX_BUF_BYTES = 131_072;

    private final String realm, login, password;
    private final Listener listener;

    private volatile boolean running = false;
    private volatile boolean registered = false;
    private volatile Socket socket;
    private final Object sendLock = new Object();
    private final Object stateLock = new Object();
    private final Object inviteLock = new Object();
    private Thread thread;

    private String localIp = "0.0.0.0";
    private int localPort = 5060;
    private String contactIp = "0.0.0.0";
    private int contactPort = 5060;
    private String regCallId = randStr(18);
    private String regTag = randStr(10);
    private int regCseq = 1;
    private volatile long regPendingSinceEl = 0L;
    private volatile long regIntervalMs = 55_000L;
    private int authChallengeCount = 0;
    private volatile long backoffMs = 2000L;

    private static class InviteState {
        String callId, from, toTagged, cseq;
        List<String> vias;
    }
    private InviteState activeInvite = null;
    private final Map<String, Long> declinedCallIds = new HashMap<>();

    public DomruSipClient(String realm, String login, String password, Listener listener) {
        this.realm = realm;
        this.login = login;
        this.password = password;
        this.listener = listener;
    }

    public boolean isRegistered() { return registered; }

    public void start() {
        synchronized (stateLock) {
            if (running) return;
            running = true;
            thread = new Thread(this::runLoop, "DomruSipThread");
            thread.setDaemon(true);
            thread.start();
        }
    }

    public void stop() {
        synchronized (stateLock) {
            running = false;
            setRegisteredLocked(false);
        }
        closeSocket();
    }

    public void reconnectNow() {
        closeSocket();
    }

    /** Immediately reject/finish the active SIP INVITE (stops intercom ringing instantly). */
    public void declineActiveCall() {
        InviteState inv;
        synchronized (inviteLock) {
            inv = activeInvite;
            activeInvite = null;
            if (inv != null && inv.callId != null) {
                declinedCallIds.put(inv.callId, SystemClock.elapsedRealtime());
            }
        }
        if (inv == null) return;
        final InviteState finalInv = inv;
        new Thread(() -> {
            try {
                sendRaw(buildResponse("486 Busy Here", finalInv.vias, finalInv.from, finalInv.toTagged, finalInv.callId, finalInv.cseq, false));
            } catch (Exception ignored) {}
        }, "SipDecline").start();
    }

    private void setRegisteredLocked(boolean ok) {
        if (registered != ok) {
            registered = ok;
            if (listener != null) listener.onSipStatus(ok);
        }
    }

    private void setRegistered(boolean ok) {
        synchronized (stateLock) {
            if (!running && ok) return;
            setRegisteredLocked(ok);
        }
    }

    private void closeSocket() {
        Socket s;
        synchronized (sendLock) {
            s = socket;
            socket = null;
        }
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void sendRaw(byte[] data) throws Exception {
        synchronized (sendLock) {
            Socket s = socket;
            if (s != null && !s.isClosed() && running) {
                OutputStream os = s.getOutputStream();
                os.write(data);
                os.flush();
            }
        }
    }

    private static String randStr(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(CHARS.charAt(RNG.nextInt(CHARS.length())));
        return sb.toString();
    }

    private static String md5(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(32);
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private byte[] buildRegister(int cseq, String authHdr) {
        String branch = "z9hG4bK" + randStr(12);
        String cip = (contactIp != null && !"0.0.0.0".equals(contactIp)) ? contactIp : localIp;
        int cport = (contactPort > 0) ? contactPort : localPort;
        StringBuilder sb = new StringBuilder();
        sb.append("REGISTER sip:").append(realm).append(" SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/TCP ").append(localIp).append(":").append(localPort).append(";rport;branch=").append(branch).append("\r\n");
        sb.append("Max-Forwards: 70\r\n");
        sb.append("From: <sip:").append(login).append("@").append(realm).append(">;tag=").append(regTag).append("\r\n");
        sb.append("To: <sip:").append(login).append("@").append(realm).append(">\r\n");
        sb.append("Call-ID: ").append(regCallId).append("\r\n");
        sb.append("CSeq: ").append(cseq).append(" REGISTER\r\n");
        sb.append("Contact: <sip:").append(login).append("@").append(cip).append(":").append(cport).append(";transport=tcp>\r\n");
        sb.append("Expires: 120\r\n");
        sb.append("User-Agent: DomruIntercomProAndroid/2.4\r\n");
        if (authHdr != null && !authHdr.isEmpty()) sb.append(authHdr).append("\r\n");
        sb.append("Content-Length: 0\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private String buildDigest(String chal, String method, String uri, String headerName) throws Exception {
        String rRealm = extractParam(chal, "realm");
        if (rRealm == null) rRealm = realm;
        String nonce = extractParam(chal, "nonce");
        if (nonce == null) nonce = "";
        String qop = extractParam(chal, "qop");
        String ha1 = md5(login + ":" + rRealm + ":" + password);
        String ha2 = md5(method + ":" + uri);
        boolean hasAuthQop = false;
        if (qop != null) {
            for (String tok : qop.split(",")) {
                if ("auth".equalsIgnoreCase(tok.trim())) {
                    hasAuthQop = true;
                    break;
                }
            }
        }
        if (hasAuthQop) {
            String nc = "00000001";
            String cnonce = randStr(10);
            String resp = md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
            return headerName + ": Digest username=\"" + login + "\", realm=\"" + rRealm
                + "\", nonce=\"" + nonce + "\", uri=\"" + uri + "\", response=\"" + resp
                + "\", algorithm=MD5, qop=auth, nc=" + nc + ", cnonce=\"" + cnonce + "\"";
        }
        String resp = md5(ha1 + ":" + nonce + ":" + ha2);
        return headerName + ": Digest username=\"" + login + "\", realm=\"" + rRealm
            + "\", nonce=\"" + nonce + "\", uri=\"" + uri + "\", response=\"" + resp + "\", algorithm=MD5";
    }

    private static String extractParam(String hdr, String key) {
        Matcher m = Pattern.compile(key + "=\"([^\"]+)\"").matcher(hdr);
        return m.find() ? m.group(1) : null;
    }

    private byte[] buildResponse(String status, List<String> vias, String from, String to, String callId, String cseq, boolean withContact) {
        StringBuilder sb = new StringBuilder();
        sb.append("SIP/2.0 ").append(status).append("\r\n");
        for (String v : vias) sb.append("Via: ").append(v).append("\r\n");
        sb.append("From: ").append(from).append("\r\n");
        sb.append("To: ").append(to).append("\r\n");
        sb.append("Call-ID: ").append(callId).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        if (withContact) {
            String cip = (contactIp != null && !"0.0.0.0".equals(contactIp)) ? contactIp : localIp;
            int cport = (contactPort > 0) ? contactPort : localPort;
            sb.append("Contact: <sip:").append(login).append("@").append(cip).append(":").append(cport).append(";transport=tcp>\r\n");
        }
        sb.append("User-Agent: DomruIntercomProAndroid/2.4\r\n");
        sb.append("Content-Length: 0\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void handleMessage(String raw) throws Exception {
        String[] lines = raw.split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) return;
        String first = lines[0];
        Map<String, String> hdrs = new HashMap<>();
        List<String> vias = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i];
            if (l.isEmpty()) break;
            int idx = l.indexOf(':');
            if (idx > 0) {
                String k = l.substring(0, idx).trim().toLowerCase();
                String v = l.substring(idx + 1).trim();
                if ("via".equals(k) || "v".equals(k)) vias.add(v);
                else if (!hdrs.containsKey(k)) hdrs.put(k, v);
            }
        }

        if (first.startsWith("SIP/2.0 ")) {
            if (!vias.isEmpty()) {
                String v0 = vias.get(0);
                Matcher mip = Pattern.compile(";received=([0-9a-fA-F\\.:]+)").matcher(v0);
                if (mip.find()) contactIp = mip.group(1);
                Matcher mrp = Pattern.compile(";rport=(\\d+)").matcher(v0);
                if (mrp.find()) {
                    try { contactPort = Integer.parseInt(mrp.group(1)); } catch (Exception ignored) {}
                }
            }
            String[] p = first.split(" ");
            int code = 0;
            try { code = p.length > 1 ? Integer.parseInt(p[1]) : 0; } catch (Exception ignored) {}
            String cseq = hdrs.getOrDefault("cseq", "");
            if (cseq.contains("REGISTER")) {
                if (code == 401 || code == 407) {
                    authChallengeCount++;
                    if (authChallengeCount > 2) {
                        // Stop storm and ask service to re-provision SIP credentials
                        running = false;
                        setRegistered(false);
                        closeSocket();
                        if (listener != null) listener.onAuthFailed();
                        return;
                    }
                    String chal = hdrs.getOrDefault("www-authenticate", hdrs.getOrDefault("proxy-authenticate", ""));
                    String hdrName = (code == 407) ? "Proxy-Authorization" : "Authorization";
                    regCseq++;
                    regPendingSinceEl = SystemClock.elapsedRealtime();
                    sendRaw(buildRegister(regCseq, buildDigest(chal, "REGISTER", "sip:" + realm, hdrName)));
                } else if (code == 200) {
                    authChallengeCount = 0;
                    regPendingSinceEl = 0L;
                    backoffMs = 2000L;
                    String ch = hdrs.getOrDefault("contact", hdrs.getOrDefault("m", ""));
                    Matcher me = Pattern.compile("(?i)expires=(\\d+)").matcher(ch);
                    if (me.find()) {
                        try {
                            long sec = Long.parseLong(me.group(1));
                            if (sec >= 20) regIntervalMs = Math.max(20_000L, Math.min(sec * 550L, 55_000L));
                        } catch (Exception ignored) {}
                    }
                    setRegistered(true);
                } else if (code == 403 || code == 404) {
                    running = false;
                    setRegistered(false);
                    closeSocket();
                    if (listener != null) listener.onAuthFailed();
                }
            }
            return;
        }

        String method = first.split(" ")[0].toUpperCase();
        String from = hdrs.getOrDefault("from", hdrs.getOrDefault("f", ""));
        String to = hdrs.getOrDefault("to", hdrs.getOrDefault("t", ""));
        String callId = hdrs.getOrDefault("call-id", hdrs.getOrDefault("i", ""));
        String cseq = hdrs.getOrDefault("cseq", "");

        if ("INVITE".equals(method)) {
            String toTagged = to.toLowerCase().contains(";tag=") ? to : (to + ";tag=" + randStr(8));
            boolean isNew;
            long nowEl = SystemClock.elapsedRealtime();
            synchronized (inviteLock) {
                Iterator<Map.Entry<String, Long>> it = declinedCallIds.entrySet().iterator();
                while (it.hasNext()) {
                    if (nowEl - it.next().getValue() > 20_000L) it.remove();
                }
                if (declinedCallIds.containsKey(callId)) {
                    sendRaw(buildResponse("486 Busy Here", vias, from, toTagged, callId, cseq, false));
                    return;
                }
                InviteState prev = activeInvite;
                InviteState st = new InviteState();
                st.callId = callId;
                st.from = from;
                st.toTagged = toTagged;
                st.cseq = cseq;
                st.vias = vias;
                activeInvite = st;
                isNew = (prev == null || !callId.equals(prev.callId));
            }
            sendRaw(buildResponse("100 Trying", vias, from, to, callId, cseq, false));
            sendRaw(buildResponse("180 Ringing", vias, from, toTagged, callId, cseq, true));
            if (isNew && listener != null) listener.onRingStart(callId);
        } else if ("CANCEL".equals(method)) {
            String toTagged = to.toLowerCase().contains(";tag=") ? to : (to + ";tag=" + randStr(8));
            sendRaw(buildResponse("200 OK", vias, from, toTagged, callId, cseq, false));
            InviteState inv;
            synchronized (inviteLock) {
                inv = (activeInvite != null && callId.equals(activeInvite.callId)) ? activeInvite : null;
                if (inv != null) activeInvite = null;
            }
            if (inv != null) {
                sendRaw(buildResponse("487 Request Terminated", inv.vias, inv.from, inv.toTagged, callId, inv.cseq, false));
            }
            if (listener != null) listener.onRingEnd(callId);
        } else if ("BYE".equals(method)) {
            sendRaw(buildResponse("200 OK", vias, from, to, callId, cseq, false));
            synchronized (inviteLock) {
                if (activeInvite != null && callId.equals(activeInvite.callId)) activeInvite = null;
            }
            if (listener != null) listener.onRingEnd(callId);
        } else if ("OPTIONS".equals(method)) {
            sendRaw(buildResponse("200 OK", vias, from, to, callId, cseq, true));
        }
    }

    private void runLoop() {
        backoffMs = 2000L;
        byte[] tmp = new byte[8192];
        while (running) {
            try {
                Socket s = new Socket();
                synchronized (sendLock) {
                    if (!running) {
                        try { s.close(); } catch (Exception ignored) {}
                        break;
                    }
                    socket = s;
                }
                s.connect(new InetSocketAddress(realm, 5060), 6000);
                if (!running) break;
                s.setSoTimeout(2500);
                s.setKeepAlive(true);
                s.setTcpNoDelay(true);
                localIp = s.getLocalAddress().getHostAddress();
                localPort = s.getLocalPort();
                contactIp = localIp;
                contactPort = localPort;

                regCallId = randStr(18);
                regCseq = 1;
                authChallengeCount = 0;
                regIntervalMs = 55_000L;
                long lastReg = SystemClock.elapsedRealtime();
                regPendingSinceEl = lastReg;
                sendRaw(buildRegister(regCseq, null));
                long lastKa = lastReg;

                ByteArrayOutputStream acc = new ByteArrayOutputStream();
                InputStream is = s.getInputStream();

                while (running) {
                    long now = SystemClock.elapsedRealtime();
                    if (regPendingSinceEl > 0L && (now - regPendingSinceEl) > 8_000L) {
                        break;
                    }
                    if (now - lastReg >= regIntervalMs) {
                        regCseq++;
                        authChallengeCount = 0;
                        regPendingSinceEl = now;
                        sendRaw(buildRegister(regCseq, null));
                        lastReg = now;
                    } else if (now - lastKa >= 20_000L) {
                        sendRaw("\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                        lastKa = now;
                    }
                    try {
                        int n = is.read(tmp);
                        if (n <= 0) break;
                        acc.write(tmp, 0, n);
                        if (acc.size() > MAX_BUF_BYTES) break;
                        byte[] all = acc.toByteArray();
                        int consumed = parseFromBuffer(all);
                        if (consumed > 0) {
                            acc.reset();
                            if (consumed < all.length) acc.write(all, consumed, all.length - consumed);
                        }
                    } catch (SocketTimeoutException ignored) {}
                }
            } catch (Exception ignored) {
            } finally {
                setRegistered(false);
                closeSocket();
            }

            if (running) {
                try { Thread.sleep(backoffMs); } catch (InterruptedException ignored) {}
                backoffMs = Math.min(backoffMs * 2, 20_000L);
            }
        }
    }

    private int parseFromBuffer(byte[] buf) throws Exception {
        int pos = 0;
        while (pos < buf.length) {
            while (pos + 1 < buf.length && buf[pos] == '\r' && buf[pos + 1] == '\n') pos += 2;
            int sep = indexOfCrlfCrlf(buf, pos);
            if (sep < 0) break;
            String head = new String(buf, pos, sep - pos, StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("(?im)^(?:content-length|l)\\s*:\\s*(\\d+)").matcher(head);
            int cl = m.find() ? Integer.parseInt(m.group(1)) : 0;
            if (cl > 65536) return buf.length;
            int total = (sep + 4) - pos + cl;
            if (pos + total > buf.length) break;
            handleMessage(head);
            pos += total;
        }
        return pos;
    }

    private static int indexOfCrlfCrlf(byte[] b, int start) {
        for (int i = start; i + 3 < b.length; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') return i;
        }
        return -1;
    }
}
