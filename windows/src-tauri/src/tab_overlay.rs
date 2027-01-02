use anyhow::{Result, ensure};
use serde::Deserialize;
use std::cell::Cell;
use tauri::Webview;
use windows::{
    Win32::{
        Foundation::{COLORREF, HINSTANCE, HWND, LPARAM, LRESULT, POINT, RECT, WPARAM},
        Graphics::Gdi::*,
        System::LibraryLoader::GetModuleHandleW,
        UI::{HiDpi::GetDpiForWindow, WindowsAndMessaging::*},
    },
    core::{PCWSTR, w},
};

thread_local! {
    static OVERLAY: Cell<HWND> = const { Cell::new(HWND(std::ptr::null_mut())) };
}

#[derive(Deserialize)]
pub(crate) struct DropHint {
    x: f64,
    y: f64,
    width: f64,
    height: f64,
    label: String,
}

#[tauri::command]
pub(crate) fn tab_drop_hint(webview: Webview, hint: Option<DropHint>) -> Result<(), String> {
    super::trusted(&webview).map_err(|error| error.to_string())?;
    let window = webview.window();
    let owner = window.clone();
    window
        .run_on_main_thread(move || {
            let result = if let Some(hint) = hint {
                show(&owner, &hint)
            } else {
                hide();
                Ok(())
            };
            if let Err(error) = result {
                hide();
                eprintln!("无法显示分栏提示：{error}");
            }
        })
        .map_err(|error| error.to_string())
}

pub(crate) fn hide() {
    OVERLAY.with(|overlay| {
        if !overlay.get().0.is_null() {
            let _ = unsafe { ShowWindow(overlay.get(), SW_HIDE) };
        }
    });
}

fn show(window: &tauri::Window, hint: &DropHint) -> Result<()> {
    let owner = HWND(window.hwnd()?.0);
    let scale = window.scale_factor()?;
    let size = window.inner_size()?;
    ensure!(
        [hint.x, hint.y, hint.width, hint.height]
            .iter()
            .all(|n| n.is_finite())
            && hint.width > 0.
            && hint.height > 0.
            && hint.label.chars().count() <= 32,
        "分栏提示区域无效"
    );
    let pixels = |n: f64, limit| (n * scale).round().clamp(0., f64::from(limit)) as i32;
    let left = pixels(hint.x, size.width);
    let top = pixels(hint.y, size.height);
    let width = pixels(hint.x + hint.width, size.width) - left;
    let height = pixels(hint.y + hint.height, size.height) - top;
    let mut origin = POINT { x: left, y: top };
    unsafe {
        if GetForegroundWindow() != owner || width <= 0 || height <= 0 {
            hide();
            return Ok(());
        }
        ensure!(
            ClientToScreen(owner, &mut origin).as_bool(),
            "无法定位分栏提示"
        );
        let overlay = OVERLAY.with(|handle| -> Result<HWND> {
            if !handle.get().0.is_null() {
                return Ok(handle.get());
            }
            let class = w!("DotConsoleTabDropOverlay");
            let instance = HINSTANCE(GetModuleHandleW(None)?.0);
            ensure!(
                RegisterClassW(&WNDCLASSW {
                    lpszClassName: class,
                    hInstance: instance,
                    lpfnWndProc: Some(paint),
                    ..Default::default()
                }) != 0,
                "无法注册分栏提示窗口"
            );
            // An owned layered window stays above the WebView2 child HWNDs without taking pointer input.
            let overlay = CreateWindowExW(
                WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW,
                class,
                w!(""),
                WS_POPUP,
                0,
                0,
                0,
                0,
                Some(owner),
                None,
                Some(instance),
                None,
            )?;
            SetLayeredWindowAttributes(overlay, COLORREF(0), 172, LWA_ALPHA)?;
            handle.set(overlay);
            Ok(overlay)
        })?;
        let label: Vec<u16> = hint.label.encode_utf16().chain([0]).collect();
        SetWindowTextW(overlay, PCWSTR(label.as_ptr()))?;
        SetWindowPos(
            overlay,
            Some(HWND_TOP),
            origin.x,
            origin.y,
            width,
            height,
            SWP_NOACTIVATE | SWP_SHOWWINDOW,
        )?;
        let _ = InvalidateRect(Some(overlay), None, false);
    }
    Ok(())
}

unsafe extern "system" fn paint(hwnd: HWND, message: u32, w: WPARAM, l: LPARAM) -> LRESULT {
    unsafe {
        if message != WM_PAINT {
            return DefWindowProcW(hwnd, message, w, l);
        }
        let mut paint = PAINTSTRUCT::default();
        let dc = BeginPaint(hwnd, &mut paint);
        let mut bounds = RECT::default();
        let _ = GetClientRect(hwnd, &mut bounds);
        let background = CreateSolidBrush(COLORREF(0xf4eaf0));
        FillRect(dc, &bounds, background);
        let _ = DeleteObject(background.into());

        let dp = |n: i32| n * GetDpiForWindow(hwnd) as i32 / 96;
        let half_width = dp(125).min((bounds.right / 2 - dp(8)).max(1));
        let half_height = dp(36).min((bounds.bottom / 2 - dp(8)).max(1));
        let x = bounds.right / 2;
        let y = bounds.bottom / 2;
        let mut frame = RECT {
            left: x - half_width,
            right: x + half_width,
            top: y - half_height,
            bottom: y + half_height,
        };
        let border = COLORREF(0x74486a);
        let pen = CreatePen(PS_DASH, 1, border);
        let old_pen = SelectObject(dc, pen.into());
        let old_brush = SelectObject(dc, GetStockObject(NULL_BRUSH));
        SetBkMode(dc, TRANSPARENT);
        let _ = Rectangle(dc, frame.left, frame.top, frame.right, frame.bottom);
        SelectObject(dc, old_brush);
        SelectObject(dc, old_pen);
        let _ = DeleteObject(pen.into());

        let font = CreateFontW(
            -dp(19),
            0,
            0,
            0,
            600,
            0,
            0,
            0,
            DEFAULT_CHARSET,
            OUT_DEFAULT_PRECIS,
            CLIP_DEFAULT_PRECIS,
            CLEARTYPE_QUALITY,
            0,
            windows::core::w!("Microsoft YaHei UI"),
        );
        let old_font = SelectObject(dc, font.into());
        SetTextColor(dc, COLORREF(0x25172a));
        let mut label = [0; 65];
        let len = GetWindowTextW(hwnd, &mut label).max(0) as usize;
        DrawTextW(
            dc,
            &mut label[..len],
            &mut frame,
            DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS | DT_NOPREFIX,
        );
        SelectObject(dc, old_font);
        let _ = DeleteObject(font.into());
        let _ = EndPaint(hwnd, &paint);
        LRESULT(0)
    }
}
