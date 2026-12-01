/**
 * F10 FR-7: hook phải xin vé MỚI mỗi lần kết nối lại.
 *
 * Vé SSE dùng một lần (AD-4). Nếu để EventSource tự kết nối lại bằng URL cũ,
 * mọi lần thử đều 401 và thanh tiến độ đứng im vĩnh viễn — đúng lỗi mà AC-7
 * muốn chặn. Test này đọc mã nguồn của hook vì không chạy được EventSource
 * trong Node.
 */

import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const here = dirname(fileURLToPath(import.meta.url));
const hook = readFileSync(join(here, "..", "src", "lib", "useVideoEvents.ts"), "utf8");

/** Lấy thân hàm bằng cách đếm ngoặc — regex non-greedy sẽ dừng ở `};` lồng bên trong. */
function extractBody(src, marker) {
  const start = src.indexOf(marker);
  assert.notEqual(start, -1, `không tìm thấy ${marker}`);
  const braceStart = src.indexOf("{", start);
  let depth = 0;
  let inString = null;
  let inTemplate = false;
  let inLineComment = false;
  let inBlockComment = false;

  for (let i = braceStart; i < src.length; i++) {
    const ch = src[i];
    const next = src[i + 1];

    if (inLineComment) {
      if (ch === "\n") inLineComment = false;
      continue;
    }
    if (inBlockComment) {
      if (ch === "*" && next === "/") {
        inBlockComment = false;
        i++;
      }
      continue;
    }
    if (inString) {
      if (ch === "\\") i++;
      else if (ch === inString) inString = null;
      continue;
    }
    if (inTemplate) {
      if (ch === "\\") i++;
      else if (ch === "`") inTemplate = false;
      continue;
    }

    if (ch === "/" && next === "/") { inLineComment = true; i++; continue; }
    if (ch === "/" && next === "*") { inBlockComment = true; i++; continue; }
    if (ch === '"' || ch === "'") { inString = ch; continue; }
    if (ch === "`") { inTemplate = true; continue; }

    if (ch === "{") depth++;
    else if (ch === "}") {
      depth--;
      if (depth === 0) return src.slice(braceStart, i + 1);
    }
  }
  throw new Error("không tìm thấy ngoặc đóng");
}

test("hook xin vé mới trong nhánh onerror thay vì để EventSource tự nối lại", () => {
  const body = extractBody(hook, "es.addEventListener(\"error\"");

  // EventSource tự nối lại sẽ dùng lại URL cũ mang vé đã dùng → 401 vĩnh viễn.
  assert.ok(body.includes("cleanup()"), "phải đóng kết nối cũ trước khi thử lại");
  assert.ok(
    body.includes("setTimeout(open"),
    "phải mở kết nối MỚI (gọi open để xin vé mới), không dựa vào auto-reconnect"
  );
});

test("backoff tăng dần và chặn ở 30 giây", () => {
  const body = extractBody(hook, "function backoffMs");

  // 1 → 2 → 4 … nhưng không vượt 30 giây (FR-7).
  assert.ok(body.includes("30_000") || body.includes("30000"), "phải chặn ở 30 giây");
  assert.ok(body.includes("1000 * 2"), "phải nhân đôi mỗi lần thử");
});

test("hook xin vé qua requestAuthTicket với purpose SSE", () => {
  assert.ok(
    hook.includes('requestAuthTicket("SSE"'),
    "phải dùng purpose SSE, không phải STREAM/DOWNLOAD"
  );
});

test("percent không bao giờ giảm khi nhận sự kiện progress", () => {
  const body = extractBody(hook, 'es.addEventListener("progress"');

  // AC-2: percent không được giảm. Server đã kẹp, client cũng phải kẹp vì sự
  // kiện có thể tới sai thứ tự khi mạng chập chờn.
  assert.ok(
    body.includes("Math.max(prev.percent"),
    "phải dùng Math.max để percent không lùi"
  );
});

test("done đóng kết nối, không để treo", () => {
  const body = extractBody(hook, 'es.addEventListener("done"');

  assert.ok(body.includes("cleanup()"), "nhận done phải đóng kết nối");
  assert.ok(body.includes("100"), "done nghĩa là 100%");
});

test("phân biệt lỗi nghiệp vụ và lỗi kết nối", () => {
  const body = extractBody(hook, 'es.addEventListener("error"');

  // MessageEvent có .data = lỗi do server gửi (WHISPER_FAILED...).
  // Event không có .data = lỗi mạng → phải thử lại, không hiện như lỗi xử lý.
  assert.ok(
    body.includes(".data"),
    "phải kiểm .data để phân biệt lỗi nghiệp vụ với lỗi mạng"
  );
  assert.ok(body.includes("retryable"), "lỗi nghiệp vụ có cờ retryable");
});

test("dọn kết nối khi unmount", () => {
  assert.ok(
    hook.includes("closedRef.current = true"),
    "unmount phải đánh dấu đã đóng để không mở lại kết nối"
  );
  assert.ok(hook.includes("clearTimeout"), "phải huỷ hẹn giờ thử lại đang chờ");
});
