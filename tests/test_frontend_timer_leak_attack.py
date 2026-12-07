import re
from pathlib import Path
import pytest

FRONTEND_PAGE_PATH = Path(__file__).resolve().parent.parent / "frontend" / "src" / "app" / "page.tsx"
FRONTEND_SMOOTH_PROGRESS_HOOK_PATH = (
    Path(__file__).resolve().parent.parent / "frontend" / "src" / "lib" / "useSmoothAnalysisProgress.ts"
)


def read_frontend_page_content() -> str:
    assert FRONTEND_PAGE_PATH.exists(), f"Không tìm thấy file: {FRONTEND_PAGE_PATH}"
    return FRONTEND_PAGE_PATH.read_text(encoding="utf-8")


def read_smooth_progress_hook_content() -> str:
    assert FRONTEND_SMOOTH_PROGRESS_HOOK_PATH.exists(), (
        f"Không tìm thấy file hook tiến độ AI: {FRONTEND_SMOOTH_PROGRESS_HOOK_PATH}"
    )
    return FRONTEND_SMOOTH_PROGRESS_HOOK_PATH.read_text(encoding="utf-8")


def extract_body(content: str, header_pattern: str) -> str | None:
    """Lấy thân một hàm bằng cách ĐẾM NGOẶC, không dùng regex non-greedy.

    Vì sao: `re.search(r"...\\{(.*?)\\n\\s*\\}\\s*;")` dừng ở dấu `};` ĐẦU TIÊN, nên
    khi thân hàm có arrow function lồng bên trong (ví dụ `const runRenderWorker =
    async () => {...};` trong handleRender) thì nó cắt cụt ngay tại đó và không bao
    giờ nhìn thấy `finally` nằm sau. Test báo "thiếu finally" trong khi code có đủ —
    đỏ giả, và người sửa sẽ đi tìm lỗi ở nơi không có lỗi.

    Cách làm: tìm vị trí mở ngoặc của thân hàm, rồi đi tiếp cho tới khi số `{` và `}`
    cân bằng. Bỏ qua ngoặc nằm trong chuỗi và template literal để không đếm nhầm.
    """
    match = re.search(header_pattern, content, re.DOTALL)
    if not match:
        return None

    # Vị trí `{` mở đầu thân hàm: ngoặc cuối cùng trong phần header khớp được.
    start = content.rfind("{", match.start(), match.end())
    if start == -1:
        return None

    depth = 0
    i = start
    n = len(content)
    in_string: str | None = None
    while i < n:
        ch = content[i]

        if in_string:
            if ch == "\\":
                i += 2
                continue
            if ch == in_string:
                in_string = None
            i += 1
            continue

        if ch in ("'", '"', "`"):
            in_string = ch
            i += 1
            continue

        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return content[start + 1:i]
        i += 1

    return None


class TestFrontendTimerLeakAttack:
    """Bộ test tấn công (Attack / Stress Tests) phát hiện lỗ hổng rò rỉ bộ nhớ (Memory Leak)

    do setInterval không được dọn dẹp (clear) đúng chuẩn trong page.tsx của SV4.
    """

    def test_attack_analyze_ai_must_have_try_finally_timer_cleanup(self):
        """[ATTACK 1] Tấn công ngoại lệ trong handleAnalyzeAI:

        Nếu API (/api/groq, /api/video/analyze) hoặc xử lý dữ liệu (normalizeContiguousSegments)
        ném ra lỗi (exception/500/timeout), mọi timer/vòng lặp tiến độ AI phải được dọn dẹp
        100% qua `try ... finally` (không bao giờ chạy ngầm vô tận gây memory leak).

        Cập nhật spec (feature/AI_process_display_2.0):
        - handleAnalyzeAI đã bỏ 2 `setInterval` thô và chuyển sang hook `useSmoothAnalysisProgress`
          (dùng `requestAnimationFrame` + fallback `setTimeout` quản lý tập trung).
        - Nếu còn dùng `setInterval` trực tiếp trong handleAnalyzeAI: bắt buộc `clearInterval` trong `finally`.
        - Nếu ủy quyền cho `useSmoothAnalysisProgress`: bắt buộc `handleAnalyzeAI` có `try ... finally`
          đóng tiến độ khi thoát bất thường VÀ hook phải gọi `cancelAnimationFrame` + `clearTimeout`
          trong `stopScheduledWork`, `fail`, và unmount cleanup.
        """
        content = read_frontend_page_content()

        # Trích xuất toàn bộ thân hàm handleAnalyzeAI (hỗ trợ cả tham số như forceRefresh từ PR #14)
        func_body = extract_body(
            content,
            r"const\s+handleAnalyzeAI\s*=\s*useCallback\(async\s*\([^)]*\)\s*=>\s*\{",
        )
        assert func_body is not None, "Không tìm thấy hàm handleAnalyzeAI trong page.tsx!"

        has_try = "try {" in func_body or "try{" in func_body
        finally_body = extract_body(func_body, r"finally\s*\{")

        if "setInterval" in func_body:
            has_clear_in_finally = finally_body is not None and "clearInterval" in finally_body
            assert has_try and has_clear_in_finally, (
                "LỖ HỔNG RÒ RỈ BỘ NHỚ: handleAnalyzeAI khởi tạo setInterval nhưng KHÔNG có khối "
                "`try ... finally` đảm bảo clearInterval! Khi API gặp lỗi ngoại lệ, timer sẽ bị bỏ rơi "
                "và chạy ngầm vô tận trong V8 engine."
            )
            return

        # Kiến trúc mới: không còn setInterval thô trong handleAnalyzeAI, ủy quyền cho useSmoothAnalysisProgress
        assert "useSmoothAnalysisProgress" in content, (
            "handleAnalyzeAI không dùng setInterval nhưng cũng không dùng useSmoothAnalysisProgress!"
        )
        assert has_try and finally_body is not None and (
            "failAnalysisProgress" in finally_body or "resetAnalysisProgress" in finally_body
        ), (
            "LỖ HỔNG RÒ RỈ BỘ NHỚ: handleAnalyzeAI phải có khối `try ... finally` đảm bảo dừng "
            "vòng lặp tiến độ AI kể cả khi thoát sớm hoặc ném lỗi bất ngờ!"
        )

        hook_src = read_smooth_progress_hook_content()
        stop_body = extract_body(hook_src, r"const\s+stopScheduledWork\s*=\s*useCallback\(\s*\(\)\s*=>\s*\{")
        assert stop_body is not None, "useSmoothAnalysisProgress thiếu stopScheduledWork!"
        assert "cancelAnimationFrame" in stop_body and "clearTimeout" in stop_body, (
            "stopScheduledWork trong useSmoothAnalysisProgress phải hủy cả requestAnimationFrame lẫn setTimeout!"
        )
        fail_body = extract_body(hook_src, r"const\s+fail\s*=\s*useCallback\(\s*\([^)]*\)\s*=>\s*\{")
        assert fail_body is not None and "stopScheduledWork()" in fail_body, (
            "fail() trong useSmoothAnalysisProgress phải gọi stopScheduledWork() để tránh leak!"
        )
        assert re.search(r"useEffect\(\s*\(\)\s*=>\s*\{\s*return\s*\(\)\s*=>\s*\{[\s\S]*?stopScheduledWork\(\)", hook_src), (
            "useSmoothAnalysisProgress phải gọi stopScheduledWork() khi component unmount!"
        )

    def test_attack_analyze_ai_secondary_ticker_must_be_tracked_in_ref(self):
        """[ATTACK 2] Tấn công bỏ rơi timer ticker phụ:

        Không được phép khởi tạo biến cục bộ `const ticker = setInterval(...)` hay handle
        `requestAnimationFrame`/`setTimeout` không được lưu vào `useRef` (vì unmount cleanup
        sẽ không thể hủy -> gây memory leak closure).

        Cập nhật spec (feature/AI_process_display_2.0):
        - Timer ticker phụ ngẫu nhiên (`analyzeTickerRef`) đã bị loại bỏ hoàn toàn để sửa lỗi
          thanh tiến độ giật 75–85% và dùng một nguồn duy nhất `useSmoothAnalysisProgress`.
        - Nếu còn dùng `setInterval` trong handleAnalyzeAI: phải lưu vào ref (`analyzeTickerRef`/`tickerTimerRef`).
        - Nếu dùng `useSmoothAnalysisProgress`: mọi handle `requestAnimationFrame` và `setTimeout`
          phải được lưu trong `useRef` (`rafIdRef`, `timeoutIdRef`) và hủy khi unmount.
        """
        content = read_frontend_page_content()

        func_body = extract_body(
            content,
            r"const\s+handleAnalyzeAI\s*=\s*useCallback\(async\s*\([^)]*\)\s*=>\s*\{",
        )
        assert func_body is not None, "Không tìm thấy hàm handleAnalyzeAI trong page.tsx!"

        has_dangling_local_ticker = bool(re.search(r"const\s+ticker\s*=\s*setInterval", func_body))
        assert not has_dangling_local_ticker, (
            "LỖ HỔNG RÒ RỈ BỘ NHỚ: ticker cập nhật modal phân tích đang dùng biến cục bộ "
            "`const ticker = setInterval(...)`! Phải dùng useRef hoặc hook quản lý vòng đời."
        )

        if "setInterval" in func_body:
            has_ref_ticker = bool(re.search(r"(analyzeTickerRef|tickerTimerRef)\.current\s*=\s*setInterval", func_body))
            assert has_ref_ticker, (
                "LỖ HỔNG RÒ RỈ BỘ NHỚ: handleAnalyzeAI tạo setInterval nhưng không lưu vào ref!"
            )
            return

        hook_src = read_smooth_progress_hook_content()
        assert "setInterval" not in hook_src, "useSmoothAnalysisProgress không được tạo setInterval ngầm!"
        assert re.search(r"const\s+rafIdRef\s*=\s*useRef", hook_src), "Thiếu rafIdRef = useRef trong hook!"
        assert re.search(r"const\s+timeoutIdRef\s*=\s*useRef", hook_src), "Thiếu timeoutIdRef = useRef trong hook!"
        assert re.search(r"rafIdRef\.current\s*=\s*requestAnimationFrame\(", hook_src), (
            "Mọi requestAnimationFrame phải được gán vào rafIdRef.current để có thể hủy khi unmount!"
        )
        assert re.search(r"timeoutIdRef\.current\s*=\s*setTimeout\(", hook_src), (
            "Mọi setTimeout dự phòng phải được gán vào timeoutIdRef.current để có thể hủy khi unmount!"
        )
        assert "cancelAnimationFrame(rafIdRef.current)" in hook_src and "clearTimeout(timeoutIdRef.current)" in hook_src, (
            "Hook phải hủy trực tiếp rafIdRef.current và timeoutIdRef.current!"
        )

    def test_attack_render_export_must_have_finally_clear_interval(self):
        """[ATTACK 3] Tấn công tiến trình render xuất bản video dài:

        Tiến trình submitRenderSegments chạy setInterval (mỗi 700ms).
        Lệnh clearInterval phải nằm trong khối `finally` của handleRender để đảm bảo
        dù render thành công, thất bại, hay ném exception bất ngờ trong nhánh thành công
        thì timer luôn luôn được giải phóng.
        """
        content = read_frontend_page_content()

        func_body = extract_body(content, r"const\s+handleRender\s*=\s*async\s*\(\)\s*=>\s*\{")
        assert func_body is not None, "Không tìm thấy hàm handleRender trong page.tsx!"

        # Tìm khối finally trong handleRender
        finally_match = re.search(r"finally\s*\{(.*?)\}", func_body, re.DOTALL)
        assert finally_match, "handleRender thiếu khối `finally`!"
        finally_body = finally_match.group(1)

        assert "clearInterval" in finally_body, (
            "LỖ HỔNG RÒ RỈ BỘ NHỚ: Trong handleRender, clearInterval chỉ đặt rải rác ở try/catch "
            "mà KHÔNG nằm trong khối `finally`! Nếu có lỗi phát sinh sau submitRenderSegments, "
            "timer 700ms sẽ tiếp tục chạy ngầm và giữ closure của hàng ngàn segment."
        )

    def test_attack_render_timer_must_be_tracked_in_ref_for_unmount(self):
        """[ATTACK 4] Tấn công unmount trong khi đang render video dài:

        Khi đang cắt clip dài 2 giờ, người dùng đóng modal hoặc thoát trang (unmount).
        Nếu timer render không được lưu trong ref, unmount cleanup không thể hủy timer,
        dẫn đến timer tiếp tục gọi setProgressPercent / setProgressSteps trên component đã unmount.
        """
        content = read_frontend_page_content()

        # Kiểm tra khai báo renderTimerRef
        has_render_timer_ref = bool(re.search(r"const\s+renderTimerRef\s*=\s*useRef", content))

        # Kiểm tra xem unmount cleanup có clear renderTimerRef không
        unmount_cleanup_match = re.search(r"return\s*\(\)\s*=>\s*\{(.*?)\};\s*\}\s*,\s*\[router\]", content, re.DOTALL)
        has_render_cleanup = False
        if unmount_cleanup_match:
            has_render_cleanup = "renderTimerRef" in unmount_cleanup_match.group(1)

        assert has_render_timer_ref and has_render_cleanup, (
            "LỖ HỔNG RÒ RỈ BỘ NHỚ: Thiếu `renderTimerRef = useRef(...)` và cơ chế dọn dẹp "
            "trong unmount cleanup! Khi người dùng thoát trang lúc render, timer vẫn chạy ngầm."
        )

    def test_attack_rapid_click_prevention_on_render_and_analyze(self):
        """[ATTACK 5] Tấn công spam click (chạy liên tiếp nhiều lần):

        Cả handleAnalyzeAI và handleRender phải có cơ chế kiểm tra và xóa sạch
        timer cũ trước khi gán timer mới:
        `if (xxxRef.current) clearInterval(xxxRef.current);`
        để ngăn chặn việc spam click tạo ra hàng chục setInterval chạy song song.
        """
        content = read_frontend_page_content()

        # Kiểm tra trong handleRender
        func_render = extract_body(content, r"const\s+handleRender\s*=\s*async\s*\(\)\s*=>\s*\{")
        assert func_render is not None, "Không tìm thấy hàm handleRender!"

        has_render_pre_clear = bool(re.search(r"if\s*\(\s*renderTimerRef\.current\s*\)\s*clearInterval\s*\(\s*renderTimerRef\.current\s*\)", func_render))

        # Kiểm tra trong handleAnalyzeAI (hỗ trợ cả tham số forceRefresh từ PR #14)
        func_analyze = extract_body(
            content,
            r"const\s+handleAnalyzeAI\s*=\s*useCallback\(async\s*\([^)]*\)\s*=>\s*\{",
        )
        assert func_analyze is not None, "Không tìm thấy hàm handleAnalyzeAI!"

        if "setInterval" in func_analyze:
            has_analyze_pre_clear = bool(re.search(r"if\s*\(\s*progressTimerRef\.current\s*\)\s*clearInterval", func_analyze))
            has_ticker_pre_clear = bool(re.search(r"if\s*\(\s*analyzeTickerRef\.current\s*\)\s*clearInterval", func_analyze))
            assert has_render_pre_clear and has_analyze_pre_clear and has_ticker_pre_clear, (
                "LỖ HỔNG RÒ RỈ BỘ NHỚ: Khi người dùng spam click, hệ thống chưa dọn sạch timer cũ "
                "trước khi khởi tạo timer mới, dẫn đến nhiều setInterval chạy chồng chéo song song!"
            )
            return

        # Cập nhật spec (feature/AI_process_display_2.0): handleAnalyzeAI gọi startAnalysisProgress()
        # của useSmoothAnalysisProgress; hàm start() bắt buộc hủy vòng rAF/timeout cũ và tăng runIdRef
        # TRƯỚC khi lên lịch frame mới để chống chạy chồng chéo khi spam click.
        assert has_render_pre_clear, "handleRender phải dọn renderTimerRef cũ trước khi tạo timer mới!"
        assert "startAnalysisProgress(" in func_analyze, (
            "handleAnalyzeAI phải khởi động tiến độ qua startAnalysisProgress()!"
        )
        hook_src = read_smooth_progress_hook_content()
        start_body = extract_body(hook_src, r"const\s+start\s*=\s*useCallback\(\s*\([^)]*\)\s*=>\s*\{")
        assert start_body is not None, "Không tìm thấy hàm start() trong useSmoothAnalysisProgress!"
        stop_pos = start_body.find("stopScheduledWork()")
        sched_pos = start_body.find("scheduleFrame()")
        assert stop_pos != -1 and sched_pos != -1 and stop_pos < sched_pos and "runIdRef.current += 1" in start_body, (
            "LỖ HỔNG RÒ RỈ BỘ NHỚ: start() trong useSmoothAnalysisProgress phải gọi stopScheduledWork() "
            "và tăng runIdRef.current TRƯỚC scheduleFrame() để chặn chạy chồng chéo khi spam click!"
        )
