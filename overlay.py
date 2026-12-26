"""게임 큰 지도(M) 위에 안 먹은 상자 점을 그리는 투명·클릭 통과 창.
app.py 가 서브프로세스로 띄우고 stdin 으로 한 줄씩 JSON 을 보낸다.
  {"mon": {"left","top","width","height"}}       창 위치 (게임 모니터)
  {"dots": [[x, y, "#rrggbb", "circle"|"square"], ...]}   화면(모니터 기준) 좌표
  {"hide": true}
"""
import ctypes
import json
import queue
import sys
import threading
import tkinter as tk

try:
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    pass

KEY = "#ff00fe"  # 이 색은 투명하게 처리됨


def main():
    q = queue.Queue()

    def reader():
        for line in sys.stdin:
            try:
                q.put(json.loads(line))
            except Exception:
                pass
        q.put({"quit": True})

    threading.Thread(target=reader, daemon=True).start()
    root = tk.Tk()
    root.overrideredirect(True)
    root.attributes("-topmost", True)
    root.attributes("-transparentcolor", KEY)
    root.configure(bg=KEY)
    cv = tk.Canvas(root, bg=KEY, highlightthickness=0)
    cv.pack(fill="both", expand=True)
    root.geometry("1x1+0+0")
    root.update_idletasks()
    # 클릭 통과 (WS_EX_TRANSPARENT | WS_EX_LAYERED | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE)
    hwnd = ctypes.windll.user32.GetParent(root.winfo_id())
    u = ctypes.windll.user32
    u.SetWindowLongW(hwnd, -20, u.GetWindowLongW(hwnd, -20) | 0x20 | 0x80000 | 0x80 | 0x08000000)
    # 스타일을 바꾸면 Tk 의 투명색 설정이 풀릴 수 있어서 다시 지정 (COLORREF = 0x00BBGGRR)
    u.SetLayeredWindowAttributes(hwnd, 0x00FE00FF, 0, 0x1)  # LWA_COLORKEY
    u.ShowWindow(hwnd, 0)  # 처음엔 숨김

    def show():  # 게임에서 포커스를 뺏지 않고 맨 위에 보이기
        u.ShowWindow(hwnd, 4)  # SW_SHOWNOACTIVATE
        u.SetWindowPos(hwnd, -1, 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0010)  # TOPMOST, NOSIZE|NOMOVE|NOACTIVATE

    def tick():
        msg = None
        while not q.empty():
            m = q.get()
            if "quit" in m:
                root.destroy()
                return
            if "mon" in m:
                mon = m["mon"]
                root.geometry(f"{mon['width']}x{mon['height']}+{mon['left']}+{mon['top']}")
            else:
                msg = m  # 최신 것만 그림
        if msg is not None:
            cv.delete("all")
            if msg.get("hide"):
                u.ShowWindow(hwnd, 0)
            else:
                for x, y, col, shape in msg.get("dots", []):
                    r = 7
                    if shape == "square":
                        cv.create_rectangle(x - r, y - r, x + r, y + r, fill=col, outline="#101010", width=2)
                    else:
                        cv.create_oval(x - r, y - r, x + r, y + r, fill=col, outline="#101010", width=2)
                show()
        root.after(30, tick)

    root.after(30, tick)
    root.mainloop()


if __name__ == "__main__":
    main()
