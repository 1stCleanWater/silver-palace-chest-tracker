"""화면을 멈춘 채 드래그로 영역을 고른다.
사용: python regionpick.py "<안내 문구>" [잘라낸 이미지 저장 경로]
결과: stdout 에 {"left":..,"top":..,"width":..,"height":..} (취소하면 빈 출력)"""
import ctypes
import json
import sys
import tkinter as tk

try:
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    pass

import mss
from PIL import Image, ImageEnhance, ImageTk


def main():
    hint = sys.argv[1] if len(sys.argv) > 1 else "영역을 드래그하세요"
    save = sys.argv[2] if len(sys.argv) > 2 and sys.argv[2] else None
    with (getattr(mss, "MSS", None) or mss.mss)() as sct:
        mon = sct.monitors[0]  # 모든 모니터 합친 영역
        if len(sys.argv) > 3:  # 미리 찍어 둔 화면 (알림이 사라지기 전에 찍은 것)
            full = Image.open(sys.argv[3]).convert("RGB")
        else:
            shot = sct.grab(mon)
            full = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
    dim = ImageEnhance.Brightness(full).enhance(0.55)

    root = tk.Tk()
    root.overrideredirect(True)
    root.attributes("-topmost", True)
    root.geometry(f"{mon['width']}x{mon['height']}+{mon['left']}+{mon['top']}")
    cv = tk.Canvas(root, highlightthickness=0, cursor="crosshair")
    cv.pack(fill="both", expand=True)
    bg = ImageTk.PhotoImage(dim)
    cv.create_image(0, 0, image=bg, anchor="nw")
    cv.create_text(mon["width"] // 2, 40, text=hint + "   (Esc 취소)", fill="#ffe08a",
                   font=("Malgun Gothic", 18, "bold"))
    st = {"x0": 0, "y0": 0, "rect": None, "patch": None, "img": None}
    result = {}

    def down(e):
        st["x0"], st["y0"] = e.x, e.y

    def move(e):
        x0, y0 = st["x0"], st["y0"]
        l, t, r, b = min(x0, e.x), min(y0, e.y), max(x0, e.x), max(y0, e.y)
        if st["rect"]:
            cv.delete(st["rect"])
        if st["patch"]:
            cv.delete(st["patch"])
        if r - l > 1 and b - t > 1:
            st["img"] = ImageTk.PhotoImage(full.crop((l, t, r, b)))
            st["patch"] = cv.create_image(l, t, image=st["img"], anchor="nw")
        st["rect"] = cv.create_rectangle(l, t, r, b, outline="#ffcc33", width=2)

    def up(e):
        x0, y0 = st["x0"], st["y0"]
        l, t, r, b = min(x0, e.x), min(y0, e.y), max(x0, e.x), max(y0, e.y)
        if r - l < 8 or b - t < 8:
            return
        if save:
            full.crop((l, t, r, b)).save(save)
        result.update(left=l + mon["left"], top=t + mon["top"], width=r - l, height=b - t)
        root.destroy()

    cv.bind("<ButtonPress-1>", down)
    cv.bind("<B1-Motion>", move)
    cv.bind("<ButtonRelease-1>", up)
    root.bind("<Escape>", lambda e: root.destroy())
    root.focus_force()
    root.mainloop()
    if result:
        print(json.dumps(result))


if __name__ == "__main__":
    main()
