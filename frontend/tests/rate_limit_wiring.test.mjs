import test from "node:test";
import assert from "node:assert/strict";

/**
 * F06 bước 5 — kiểm chứng phần nối dây: apiFetch gặp 429 thì phát sự kiện
 * "autocut:ratelimited" kèm thông tin đã đọc từ body, và KHÔNG tự thử lại.
 */

// window giả tối thiểu, chỉ có phần apiFetch và giao diện cần.
const listeners = new Map();
globalThis.window = {
  addEventListener(type, fn) {
    if (!listeners.has(type)) listeners.set(type, []);
    listeners.get(type).push(fn);
  },
  removeEventListener(type, fn) {
    const arr = listeners.get(type) ?? [];
    const i = arr.indexOf(fn);
    if (i >= 0) arr.splice(i, 1);
  },
  dispatchEvent(event) {
    for (const fn of listeners.get(event.type) ?? []) fn(event);
    return true;
  },
};

let fetchCalls = [];

function stubFetch(handler) {
  fetchCalls = [];
  globalThis.fetch = async (url, init) => {
    fetchCalls.push({ url: String(url), init });
    return handler(url, init);
  };
}

function jsonResponse(status, body, headers = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

const { apiFetch } = await import("../src/lib/http.ts");
const { RATE_LIMITED_EVENT } = await import("../src/lib/rateLimitFeedback.ts");

function captureEvents() {
  const seen = [];
  const fn = (e) => seen.push(e.detail);
  window.addEventListener(RATE_LIMITED_EVENT, fn);
  return { seen, stop: () => window.removeEventListener(RATE_LIMITED_EVENT, fn) };
}

const wait = (ms = 60) => new Promise((r) => setTimeout(r, ms));

test("apiFetch: 429 phát sự kiện kèm retryAfterSeconds và group", async () => {
  stubFetch(() =>
    jsonResponse(
      429,
      {
        error: {
          code: "RATE_LIMITED",
          message: "Bạn đã dùng hết lượt phân tích AI. Thử lại sau 23 phút.",
          details: { group: "analyze", retryAfterSeconds: 1380 },
        },
      },
      { "Retry-After": "1380" }
    )
  );

  const cap = captureEvents();
  const res = await apiFetch("http://x/api/video/analyze", { method: "POST" });
  await wait();

  assert.equal(res.status, 429);
  assert.equal(cap.seen.length, 1, "phải phát đúng một sự kiện");
  assert.equal(cap.seen[0].group, "analyze");
  assert.equal(cap.seen[0].retryAfterSeconds, 1380);
  assert.match(cap.seen[0].message, /23 phút/);
  cap.stop();
});

test("apiFetch: KHÔNG tự thử lại khi bị 429", async () => {
  stubFetch(() =>
    jsonResponse(429, { error: { message: "chậm thôi" } }, { "Retry-After": "30" })
  );

  await apiFetch("http://x/api/video/analyze", { method: "POST" });
  await wait();

  assert.equal(fetchCalls.length, 1,
    "chỉ được gọi backend một lần — thử lại sẽ đốt thêm lượt");
});

test("apiFetch: 429 vẫn để chỗ gọi đọc được body", async () => {
  stubFetch(() =>
    jsonResponse(429, {
      error: { code: "RATE_LIMITED", message: "hết lượt", details: { retryAfterSeconds: 5 } },
    })
  );

  const res = await apiFetch("http://x/api/video/analyze", { method: "POST" });
  const body = await res.json();

  assert.equal(body.error.code, "RATE_LIMITED",
    "body phải còn đọc được — apiFetch dùng clone() nên không ăn mất body");
});

test("apiFetch: 200 không phát sự kiện 429", async () => {
  stubFetch(() => jsonResponse(200, { ok: true }));

  const cap = captureEvents();
  const res = await apiFetch("http://x/api/video/list");
  await wait();

  assert.equal(res.status, 200);
  assert.equal(cap.seen.length, 0);
  cap.stop();
});

test("apiFetch: 500 cũng không phát sự kiện 429", async () => {
  stubFetch(() => jsonResponse(500, { error: "lỗi server" }));

  const cap = captureEvents();
  await apiFetch("http://x/api/video/list");
  await wait();

  assert.equal(cap.seen.length, 0, "chỉ 429 mới là bị giới hạn");
  cap.stop();
});

test("apiFetch: 429 dạng lỗi thô của Next vẫn có retryAfterSeconds", async () => {
  stubFetch(() =>
    jsonResponse(429, { error: "Bạn đã gửi quá nhiều tin nhắn." }, { "Retry-After": "45" })
  );

  const cap = captureEvents();
  await apiFetch("http://x/api/chat", { method: "POST" });
  await wait();

  assert.equal(cap.seen.length, 1);
  assert.equal(cap.seen[0].retryAfterSeconds, 45);
  assert.match(cap.seen[0].message, /quá nhiều tin nhắn/);
  cap.stop();
});
