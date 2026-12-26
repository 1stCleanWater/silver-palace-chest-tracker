package st.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.GDI32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinGDI
import com.sun.jna.platform.win32.WinUser
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.awt.Window

/** 실제 화면 픽셀 기준 사각형 */
data class PxRect(val x: Int, val y: Int, val w: Int, val h: Int) {
    fun contains(px: Int, py: Int) = px >= x && py >= y && px < x + w && py < y + h
}

/** 윈도우 기능 모음 (화면 캡처, 창 스타일) */
object Win {
    private val u = User32.INSTANCE
    private val g = GDI32.INSTANCE

    /**
     * 화면 일부를 BGR Mat 으로. 일반 BitBlt 라서 반투명(레이어드) 창은 찍히지 않는다
     * → 트래커 창과 점 표시 창은 캡처에 안 들어가고 게임 화면만 찍힌다.
     */
    fun grab(r: PxRect): Mat? {
        if (r.w <= 0 || r.h <= 0) return null
        val screen = u.GetDC(null) ?: return null
        val mem = g.CreateCompatibleDC(screen)
        val bmp = g.CreateCompatibleBitmap(screen, r.w, r.h)
        val old = g.SelectObject(mem, bmp)
        try {
            if (!g.BitBlt(mem, 0, 0, r.w, r.h, screen, r.x, r.y, GDI32.SRCCOPY)) return null
            val bmi = WinGDI.BITMAPINFO()
            bmi.bmiHeader.biWidth = r.w
            bmi.bmiHeader.biHeight = -r.h          // 위에서 아래로
            bmi.bmiHeader.biPlanes = 1
            bmi.bmiHeader.biBitCount = 32
            bmi.bmiHeader.biCompression = WinGDI.BI_RGB
            val buf = Memory(r.w.toLong() * r.h * 4)
            g.GetDIBits(screen, bmp, 0, r.h, buf, bmi, WinGDI.DIB_RGB_COLORS)
            val bgra = Mat(r.h, r.w, CvType.CV_8UC4)
            bgra.put(0, 0, buf.getByteArray(0, r.w * r.h * 4))
            return Mat().also { Imgproc.cvtColor(bgra, it, Imgproc.COLOR_BGRA2BGR); bgra.release() }
        } finally {
            g.SelectObject(mem, old); g.DeleteObject(bmp); g.DeleteDC(mem); u.ReleaseDC(null, screen)
        }
    }

    /** 지금 맨 앞 창(게임)이 있는 모니터. 없으면 주 모니터 */
    fun gameMonitor(): PxRect {
        val fg = u.GetForegroundWindow()
        val mon = u.MonitorFromWindow(fg, WinUser.MONITOR_DEFAULTTOPRIMARY)
        val info = WinUser.MONITORINFO()
        u.GetMonitorInfo(mon, info)
        val rc = info.rcMonitor
        return PxRect(rc.left, rc.top, rc.right - rc.left, rc.bottom - rc.top)
    }

    fun monitorOf(px: Int, py: Int): PxRect {
        val pt = WinDef.POINT.ByValue(px, py)
        val mon = u.MonitorFromPoint(pt, WinUser.MONITOR_DEFAULTTOPRIMARY)
        val info = WinUser.MONITORINFO()
        u.GetMonitorInfo(mon, info)
        val rc = info.rcMonitor
        return PxRect(rc.left, rc.top, rc.right - rc.left, rc.bottom - rc.top)
    }

    fun hwnd(w: Window): WinDef.HWND = WinDef.HWND(Native.getComponentPointer(w))

    fun windowRect(w: Window): PxRect? = runCatching {
        val r = WinDef.RECT()
        u.GetWindowRect(hwnd(w), r)
        PxRect(r.left, r.top, r.right - r.left, r.bottom - r.top)
    }.getOrNull()

    private const val WS_EX_NOACTIVATE = 0x08000000
    private const val WS_EX_TOOLWINDOW = 0x00000080
    private const val WS_EX_TRANSPARENT = 0x00000020
    private const val WS_EX_LAYERED = 0x00080000

    /**
     * 눌러도 게임에서 포커스를 뺏지 않는 창으로. 클릭은 트래커가 받지만 키보드·화면은 게임에 그대로 남는다
     * → 지도를 누른 뒤 Alt+Tab 할 필요가 없다.
     */
    fun makeNoActivate(w: Window, clickThrough: Boolean = false) {
        val h = hwnd(w)
        var st = u.GetWindowLong(h, WinUser.GWL_EXSTYLE) or WS_EX_NOACTIVATE or WS_EX_TOOLWINDOW
        st = if (clickThrough) st or WS_EX_TRANSPARENT or WS_EX_LAYERED else st and WS_EX_TRANSPARENT.inv()
        u.SetWindowLong(h, WinUser.GWL_EXSTYLE, st)
    }

    /** 창을 화면 픽셀 좌표로 정확히 옮기기 (맨 위, 포커스 안 뺏음) */
    fun place(w: Window, r: PxRect) {
        u.SetWindowPos(hwnd(w), WinDef.HWND(Pointer.createConstant(-1)), r.x, r.y, r.w, r.h,
            WinUser.SWP_NOACTIVATE or WinUser.SWP_SHOWWINDOW)
    }

    fun topmost(w: Window) {
        u.SetWindowPos(hwnd(w), WinDef.HWND(Pointer.createConstant(-1)), 0, 0, 0, 0,
            WinUser.SWP_NOACTIVATE or WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE)
    }
}
