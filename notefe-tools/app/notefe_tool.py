"""Note FE Flash Helper: flash/back up/restore the BOOT partition over adb (phone in TWRP)."""
import os, subprocess, sys, threading, shutil
import tkinter as tk
from tkinter import filedialog, messagebox, scrolledtext

BOOT = "/dev/block/by-name/BOOT"

def base_dir():
    return getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))

def adb_path():
    exe = "adb.exe" if os.name == "nt" else "adb"
    for p in (os.path.join(base_dir(), "platform-tools", exe), shutil.which("adb")):
        if p and os.path.exists(p):
            return p
    return None

class App(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title("Note FE Flash Helper")
        self.geometry("640x460")
        self.adb = adb_path()
        f = tk.Frame(self); f.pack(fill="x", padx=10, pady=8)
        for text, cmd in (("Check phone", self.check), ("Flash image...", self.flash),
                          ("Back up BOOT", self.backup), ("Restore backup...", self.restore),
                          ("Reboot", self.reboot)):
            tk.Button(f, text=text, command=lambda c=cmd: self.run(c)).pack(side="left", padx=3)
        self.log = scrolledtext.ScrolledText(self, state="disabled", height=22)
        self.log.pack(fill="both", expand=True, padx=10, pady=4)
        self.say("Phone must be in TWRP, connected by USB." if self.adb else "adb not found.")

    def say(self, t):
        self.log.config(state="normal"); self.log.insert("end", t + "\n")
        self.log.see("end"); self.log.config(state="disabled")

    def sh(self, *a):
        self.say("$ adb " + " ".join(a))
        r = subprocess.run([self.adb, *a], capture_output=True, text=True)
        out = (r.stdout + r.stderr).strip()
        if out: self.say(out)
        return r.returncode, r.stdout.strip()

    def run(self, fn):
        if not self.adb:
            messagebox.showerror("adb", "adb not found"); return
        threading.Thread(target=fn, daemon=True).start()

    def check(self):
        rc, out = self.sh("devices")
        rc, out = self.sh("shell", f"ls -l {BOOT}")
        self.say("OK: BOOT partition found." if rc == 0 else "Phone not ready (TWRP + USB?).")

    def write_boot(self, local):
        size = os.path.getsize(local)
        name = os.path.basename(local)
        self.sh("push", local, f"/sdcard/{name}")
        rc, out = self.sh("shell", f"ls -l /sdcard/{name}")
        if str(size) not in out:
            self.say(f"STOP: size on phone differs from {size}. Not flashing."); return False
        rc, _ = self.sh("shell", f"dd if=/sdcard/{name} of={BOOT} bs=4096 && sync")
        self.say("Flashed." if rc == 0 else "dd failed.")
        return rc == 0

    def flash(self):
        p = filedialog.askopenfilename(title="Boot image", filetypes=[("Image", "*.img")])
        if p and messagebox.askyesno("Flash", f"Write {os.path.basename(p)} to BOOT?"):
            if self.write_boot(p) and messagebox.askyesno("Reboot", "Reboot now?"):
                self.sh("reboot")

    def backup(self):
        d = filedialog.askdirectory(title="Save backup to")
        if not d: return
        self.sh("shell", f"dd if={BOOT} of=/sdcard/boot_backup.img bs=4096 && sync")
        self.sh("pull", "/sdcard/boot_backup.img", os.path.join(d, "boot_backup.img"))
        self.say("Backup saved.")

    def restore(self):
        p = filedialog.askopenfilename(title="Backup image", filetypes=[("Image", "*.img")])
        if p and messagebox.askyesno("Restore", "Write this backup to BOOT?"):
            self.write_boot(p)

    def reboot(self):
        self.sh("reboot")

if __name__ == "__main__":
    App().mainloop()
