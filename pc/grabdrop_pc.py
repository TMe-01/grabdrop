"""GrabDrop PC: receives files from the GrabDrop Android app over local Wi-Fi (no internet needed).

Protocol (phone = client, PC = server):
  UDP 40111  phone broadcasts "GRABDROP_DISCOVER" -> PC answers "GRABDROP_HERE:<tcp_port>:<hostname>"
  TCP 40112  phone sends one JSON line {"v":1,"name":..,"size":..}\n
             PC replies "WAIT\n", then "GO\n" (accepted) or "NO\n" (declined/timeout)
             phone streams <size> raw bytes, PC replies "OK\n"
"""
import json
import math
import os
import queue
import re
import socket
import sys
import threading
import time
import traceback

try:
    import tkinter as tk
    from tkinter import ttk
except Exception:  # headless test environments
    tk = None
    ttk = None

UDP_PORT = 40111
TCP_PORT = 40112
SAVE_DIR = os.path.join(os.path.expanduser("~"), "Downloads", "GrabDrop")


def safe_name(name):
    name = os.path.basename(str(name).replace("\\", "/"))
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name).strip(" .")
    return name or "file_%d" % int(time.time())


def unique_path(path):
    base, ext = os.path.splitext(path)
    n = 1
    while os.path.exists(path):
        path = "%s (%d)%s" % (base, n, ext)
        n += 1
    return path


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            ips.add(ip)
    except Exception:
        pass
    return sorted(i for i in ips if not i.startswith("127.")) or ["?"]


# ---------------------------------------------------------------- receiver core
class Receiver:
    def __init__(self, events, save_dir=SAVE_DIR, udp_port=UDP_PORT, tcp_port=TCP_PORT):
        self.events = events
        self.save_dir = save_dir
        self.udp_port = udp_port
        self.tcp_port = tcp_port
        self.auto_accept = False
        self.accept_timeout = 40
        self.pending = None
        self._lock = threading.Lock()
        self._stop = threading.Event()

    def start(self):
        threading.Thread(target=self._udp_loop, daemon=True).start()
        threading.Thread(target=self._tcp_loop, daemon=True).start()

    def stop(self):
        self._stop.set()

    def decide(self, ok):
        with self._lock:
            req = self.pending
        if req is not None:
            req["accepted"] = ok
            req["event"].set()

    def _udp_loop(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("", self.udp_port))
            s.settimeout(1)
        except OSError as e:
            self.events.put(("error", "UDP discovery unavailable: %s" % e))
            return
        host = socket.gethostname()
        while not self._stop.is_set():
            try:
                data, addr = s.recvfrom(256)
            except socket.timeout:
                continue
            except OSError:
                break
            if data.startswith(b"GRABDROP_DISCOVER"):
                s.sendto(("GRABDROP_HERE:%d:%s" % (self.tcp_port, host)).encode(), addr)

    def _tcp_loop(self):
        try:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
            srv.bind(("", self.tcp_port))
            srv.listen(4)
            srv.settimeout(1)
        except OSError as e:
            self.events.put(("error", "Cannot listen on port %d: %s" % (self.tcp_port, e)))
            return
        self.events.put(("status", "Listening on port %d" % self.tcp_port))
        while not self._stop.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle, args=(conn, addr), daemon=True).start()

    @staticmethod
    def _readline(conn):
        buf = bytearray()
        while True:
            c = conn.recv(1)
            if not c:
                raise ConnectionError("connection closed")
            if c == b"\n":
                return buf.decode("utf-8", "replace")
            buf += c
            if len(buf) > 65536:
                raise ValueError("header too long")

    def _handle(self, conn, addr):
        try:
            conn.settimeout(15)
            header = json.loads(self._readline(conn))
            name = safe_name(header["name"])
            size = int(header["size"])
            if size <= 0:
                raise ValueError("bad size")
            conn.sendall(b"WAIT\n")
            req = {"event": threading.Event(), "accepted": False,
                   "name": name, "size": size, "addr": addr[0]}
            with self._lock:
                busy = self.pending is not None
                if not busy:
                    self.pending = req
            if busy:
                conn.sendall(b"NO\n")
                return
            self.events.put(("incoming", req))
            if self.auto_accept:
                self.decide(True)
            req["event"].wait(self.accept_timeout)
            with self._lock:
                self.pending = None
            self.events.put(("pending_done",))
            if not req["accepted"]:
                conn.sendall(b"NO\n")
                self.events.put(("status", "Request declined or timed out"))
                return
            conn.sendall(b"GO\n")
            self._receive(conn, name, size)
        except Exception as e:
            with self._lock:
                self.pending = None
            self.events.put(("pending_done",))
            self.events.put(("error", "%s" % e))
        finally:
            try:
                conn.close()
            except Exception:
                pass

    def _receive(self, conn, name, size):
        os.makedirs(self.save_dir, exist_ok=True)
        path = unique_path(os.path.join(self.save_dir, name))
        conn.settimeout(30)
        got, last, t0 = 0, 0.0, time.time()
        self.events.put(("progress", "RECEIVING", 0, size, name, t0))
        try:
            with open(path, "wb") as f:
                buf = bytearray(1 << 20)
                mv = memoryview(buf)
                while got < size:
                    n = conn.recv_into(mv, min(len(buf), size - got))
                    if n == 0:
                        raise ConnectionError("phone disconnected")
                    f.write(mv[:n])
                    got += n
                    now = time.time()
                    if now - last > 0.1:
                        last = now
                        self.events.put(("progress", "RECEIVING", got, size, name, t0))
            conn.sendall(b"OK\n")
        except Exception:
            try:
                os.remove(path)
            except OSError:
                pass
            self.events.put(("progress", "FAILED", got, size, name, t0))
            raise
        self.events.put(("progress", "DONE", size, size, name, t0))
        self.events.put(("saved", path))


# ---------------------------------------------------------------- gestures
TIPS = [(8, 6), (12, 10), (16, 14), (20, 18)]


def classify(lm):
    def d(a, b):
        return math.hypot(lm[a].x - lm[b].x, lm[a].y - lm[b].y)
    ext = sum(1 for tip, pip in TIPS if d(tip, 0) > d(pip, 0) * 1.05)
    if ext >= 4:
        return "open"
    if ext <= 1:
        return "closed"
    return None


class GestureFSM:
    """open->closed = GRAB, closed->open = DROP (debounced 3 frames)."""
    def __init__(self):
        self.stable = None
        self.cand = None
        self.streak = 0
        self.lost = 0

    def feed(self, cls, has_hand):
        if not has_hand:
            self.lost += 1
            if self.lost == 21:
                self.stable = self.cand = None
                self.streak = 0
                return None, "no hand"
            return None, None
        self.lost = 0
        if cls is None:
            return None, None
        if cls == self.cand:
            self.streak += 1
        else:
            self.cand, self.streak = cls, 1
        if self.streak >= 3 and cls != self.stable:
            prev, self.stable = self.stable, cls
            ev = None
            if prev == "open" and cls == "closed":
                ev = "GRAB"
            elif prev == "closed" and cls == "open":
                ev = "DROP"
            return ev, cls
        return None, None


class GestureThread(threading.Thread):
    def __init__(self, on_state, on_gesture, on_fail):
        super().__init__(daemon=True)
        self.on_state, self.on_gesture, self.on_fail = on_state, on_gesture, on_fail
        self._stop_evt = threading.Event()

    def stop(self):
        self._stop_evt.set()

    def run(self):
        try:
            import cv2
            import mediapipe as mp
            cap = cv2.VideoCapture(0, cv2.CAP_DSHOW) if os.name == "nt" else cv2.VideoCapture(0)
            if not cap.isOpened():
                raise RuntimeError("cannot open webcam")
            hands = mp.solutions.hands.Hands(
                max_num_hands=1, model_complexity=0,
                min_detection_confidence=0.6, min_tracking_confidence=0.5)
        except Exception as e:
            self.on_fail("Webcam gestures unavailable: %s" % e)
            return
        fsm = GestureFSM()
        try:
            while not self._stop_evt.is_set():
                ok, frame = cap.read()
                if not ok:
                    time.sleep(0.05)
                    continue
                res = hands.process(cv2.cvtColor(frame, cv2.COLOR_BGR2RGB))
                if res.multi_hand_landmarks:
                    cls = classify(res.multi_hand_landmarks[0].landmark)
                    ev, st = fsm.feed(cls, True)
                else:
                    ev, st = fsm.feed(None, False)
                if st:
                    self.on_state(st)
                if ev:
                    self.on_gesture(ev)
                time.sleep(0.02)
        finally:
            cap.release()
            hands.close()


# ---------------------------------------------------------------- GUI
def mb(b):
    return "%.1f MB" % (b / 1048576.0)


def fmt_time(sec):
    sec = int(max(0, sec))
    return "%02d:%02d" % (sec // 60, sec % 60)


class App:
    def __init__(self, root):
        self.root = root
        self.events = queue.Queue()
        self.rx = Receiver(self.events)
        self.gesture = None
        self.active = False
        self.last = None
        self.t0 = self.t_end = 0.0
        self.sample_t = 0.0
        self.sample_done = 0
        self.speed = 0.0

        root.title("GrabDrop PC")
        root.geometry("600x560")
        pad = {"padx": 12, "pady": 4}
        ips = "   ".join("%s:%d" % (ip, TCP_PORT) for ip in local_ips())
        ttk.Label(root, text="This PC (type in phone if auto-discovery fails):", font=("Segoe UI", 9)).pack(anchor="w", **pad)
        ttk.Label(root, text=ips, font=("Segoe UI", 16, "bold")).pack(anchor="w", **pad)

        self.auto_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(root, text="Auto-accept incoming files", variable=self.auto_var,
                        command=lambda: setattr(self.rx, "auto_accept", self.auto_var.get())).pack(anchor="w", **pad)
        self.cam_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(root, text="Use webcam DROP gesture (fist -> open palm) to accept",
                        variable=self.cam_var, command=self.toggle_cam).pack(anchor="w", **pad)
        self.hand_label = ttk.Label(root, text="hand: -")
        self.hand_label.pack(anchor="w", **pad)

        box = ttk.LabelFrame(root, text="Incoming")
        box.pack(fill="x", **pad)
        self.pending_label = ttk.Label(box, text="Nothing incoming", wraplength=560, justify="left")
        self.pending_label.pack(anchor="w", padx=8, pady=4)
        row = ttk.Frame(box)
        row.pack(anchor="w", padx=8, pady=4)
        self.accept_btn = ttk.Button(row, text="Accept", state="disabled", command=lambda: self.rx.decide(True))
        self.reject_btn = ttk.Button(row, text="Reject", state="disabled", command=lambda: self.rx.decide(False))
        self.accept_btn.pack(side="left", padx=4)
        self.reject_btn.pack(side="left", padx=4)

        self.bar = ttk.Progressbar(root, maximum=100)
        self.bar.pack(fill="x", **pad)
        self.progress_label = ttk.Label(root, text="No transfer yet", justify="left", font=("Segoe UI", 10))
        self.progress_label.pack(anchor="w", **pad)

        ttk.Button(root, text="Open received folder", command=self.open_folder).pack(anchor="w", **pad)
        self.log_box = tk.Text(root, height=8, state="disabled", font=("Consolas", 9))
        self.log_box.pack(fill="both", expand=True, **pad)

        root.protocol("WM_DELETE_WINDOW", self.close)
        self.rx.start()
        self.log("Ready. In the phone: tick 'Send to PC', pick a file, then GRAB.")
        self.pump()

    def log(self, m):
        self.log_box.config(state="normal")
        self.log_box.insert("end", time.strftime("%H:%M:%S ") + m + "\n")
        self.log_box.see("end")
        self.log_box.config(state="disabled")

    def open_folder(self):
        os.makedirs(SAVE_DIR, exist_ok=True)
        try:
            os.startfile(SAVE_DIR)
        except Exception:
            self.log("Folder: " + SAVE_DIR)

    def toggle_cam(self):
        if self.cam_var.get():
            self.gesture = GestureThread(
                lambda s: self.events.put(("hand", s)),
                lambda g: self.events.put(("gesture", g)),
                lambda m: self.events.put(("cam_failed", m)))
            self.gesture.start()
        elif self.gesture:
            self.gesture.stop()
            self.gesture = None
            self.hand_label.config(text="hand: -")

    def close(self):
        if self.gesture:
            self.gesture.stop()
        self.rx.stop()
        self.root.destroy()

    def pump(self):
        try:
            while True:
                try:
                    self.handle(self.events.get_nowait())
                except queue.Empty:
                    break
                except Exception as e:
                    self.log("ui error: %s" % e)
        finally:
            if self.active:
                self.render()
            self.root.after(100, self.pump)

    def handle(self, ev):
        kind = ev[0]
        if kind == "incoming":
            req = ev[1]
            self.pending_label.config(text="Incoming: %s (%s) from %s\nDo DROP on the PC webcam or press Accept." %
                                      (req["name"], mb(req["size"]), req["addr"]))
            self.accept_btn.config(state="normal")
            self.reject_btn.config(state="normal")
            self.log("incoming %s" % req["name"])
        elif kind == "pending_done":
            self.pending_label.config(text="Nothing incoming")
            self.accept_btn.config(state="disabled")
            self.reject_btn.config(state="disabled")
        elif kind == "progress":
            _, phase, done, total, name, t0 = ev
            if phase == "RECEIVING" and not self.active:
                self.active, self.t0 = True, t0
                self.sample_t, self.sample_done, self.speed = time.time(), 0, 0.0
            if phase in ("DONE", "FAILED"):
                self.active, self.t_end = False, time.time()
            self.last = (phase, done, total, name)
            self.render()
        elif kind == "saved":
            self.log("saved: %s" % ev[1])
        elif kind in ("status", "error"):
            self.log(ev[1])
        elif kind == "hand":
            self.hand_label.config(text="hand: %s" % ev[1])
        elif kind == "gesture":
            if ev[1] == "DROP" and self.rx.pending is not None:
                self.log("DROP gesture: accepted")
                self.rx.decide(True)
        elif kind == "cam_failed":
            self.cam_var.set(False)
            self.gesture = None
            self.log(ev[1])

    def render(self):
        if not self.last:
            return
        phase, done, total, name = self.last
        now = time.time()
        elapsed = (now if self.active else self.t_end) - self.t0
        if self.active and now - self.sample_t >= 1.0:
            self.speed = (done - self.sample_done) / (now - self.sample_t)
            self.sample_t, self.sample_done = now, done
        pct = int(done * 100 / total) if total else 0
        self.bar["value"] = 100 if phase == "DONE" else pct
        rate = "%.2f MB/s" % (self.speed / 1048576.0)
        if phase == "RECEIVING":
            left = fmt_time((total - done) / self.speed) if self.speed > 1 else "--:--"
            txt = "Receiving %s\n%d%%  -  %s / %s\n%s  -  Elapsed %s  -  Left ~%s" % (
                name, pct, mb(done), mb(total), rate, fmt_time(elapsed), left)
        elif phase == "DONE":
            avg = total / elapsed if elapsed > 0 else 0
            txt = "Received OK: %s\n%s in %s (avg %.2f MB/s)" % (name, mb(total), fmt_time(elapsed), avg / 1048576.0)
        else:
            txt = "Transfer failed after %s" % fmt_time(elapsed)
        self.progress_label.config(text=txt)


def main():
    if tk is None:
        print("tkinter is missing")
        sys.exit(1)
    try:
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        pass
    root = tk.Tk()
    App(root)
    root.mainloop()


if __name__ == "__main__":
    try:
        main()
    except Exception:
        err = traceback.format_exc()
        try:
            with open(os.path.join(os.path.expanduser("~"), "grabdrop_pc_crash.txt"), "w") as f:
                f.write(err)
        except Exception:
            pass
        raise
