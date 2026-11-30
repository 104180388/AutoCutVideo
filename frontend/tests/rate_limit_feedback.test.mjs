import test from "node:test";
import assert from "node:assert/strict";
import {
  parseRateLimitError,
  describeRetryAfter,
  createRetryCountdown,
} from "../src/lib/rateLimitFeedback.ts";

// ------------------------------------------------------- đọc lỗi 429

test("parseRateLimitError: đọc body FR-3 của backend Spring", () => {
  const body = {
    error: {
      code: "RATE_LIMITED",
      message: "Bạn đã dùng hết lượt phân tích AI. Thử lại sau 23 phút.",
      details: { group: "analyze", retryAfterSeconds: 1380 },
    },
  };

  const parsed = parseRateLimitError(429, body, null);

  assert.equal(parsed?.code, "RATE_LIMITED");
  assert.equal(parsed?.group, "analyze");
  assert.equal(parsed?.retryAfterSeconds, 1380);
  assert.match(parsed?.message ?? "", /23 phút/);
});

test("parseRateLimitError: body dạng chuỗi lỗi của Next vẫn đọc được", () => {
  const body = { error: "Too many requests" };
  const parsed = parseRateLimitError(429, body, "120");
  assert.equal(parsed?.retryAfterSeconds, 120, "không có details thì lấy Retry-After header");
  assert.equal(parsed?.message, "Too many requests");
});

test("parseRateLimitError: thiếu hết thì vẫn trả về đối tượng dùng được", () => {
  const parsed = parseRateLimitError(429, null, null);
  assert.ok(parsed);
  assert.equal(parsed?.retryAfterSeconds, 60, "mặc định 60 giây để nút đếm ngược có số");
  assert.ok((parsed?.message ?? "").length > 0, "phải có thông báo dự phòng");
});

test("parseRateLimitError: mã khác 429 thì trả null", () => {
  assert.equal(parseRateLimitError(500, { error: { code: "RATE_LIMITED" } }, "10"), null);
  assert.equal(parseRateLimitError(200, null, null), null);
  assert.equal(parseRateLimitError(401, null, null), null);
});

test("parseRateLimitError: Retry-After header được ưu tiên hơn giá trị thiếu", () => {
  const parsed = parseRateLimitError(429, { error: { message: "chậm thôi" } }, "45");
  assert.equal(parsed?.retryAfterSeconds, 45);
});

// --------------------------------------------------------- câu chữ hiển thị

test("describeRetryAfter: giây, phút, giờ đọc được bằng tiếng Việt", () => {
  assert.equal(describeRetryAfter(30), "30 giây");
  assert.equal(describeRetryAfter(60), "1 phút");
  assert.equal(describeRetryAfter(1380), "23 phút");
  assert.equal(describeRetryAfter(3660), "1 giờ 1 phút");
});

test("describeRetryAfter: không bao giờ trả chuỗi rỗng hay số âm", () => {
  assert.equal(describeRetryAfter(0), "1 giây");
  assert.equal(describeRetryAfter(-5), "1 giây");
});

// ------------------------------------------------------- đếm ngược cho nút

test("createRetryCountdown: đếm về 0 rồi báo xong đúng một lần", () => {
  let now = 0;
  const countdown = createRetryCountdown(3, () => now);

  assert.equal(countdown.remaining(), 3);
  now = 1000;
  assert.equal(countdown.remaining(), 2);
  now = 3000;
  assert.equal(countdown.remaining(), 0, "hết giờ thì về 0, không âm");
  assert.equal(countdown.isDone(), true);

  now = 10_000;
  assert.equal(countdown.remaining(), 0, "vẫn 0, không âm dù qua lâu");
});

test("createRetryCountdown: làm tròn lên để không hiện 0 khi chưa xong", () => {
  let now = 0;
  const countdown = createRetryCountdown(5, () => now);

  now = 4500; // còn 500 ms
  assert.equal(countdown.remaining(), 1, "còn 0,5 giây phải hiện 1, không hiện 0");
});

test("createRetryCountdown: không bắt đầu thì chưa tính giờ", () => {
  let now = 0;
  const countdown = createRetryCountdown(10, () => now);
  assert.equal(countdown.isDone(), false);
  now = 11_000;
  assert.equal(countdown.isDone(), true, "10 giây sau phải xong");
});

test("createRetryCountdown: label hiển thị trên nút", () => {
  let now = 0;
  const countdown = createRetryCountdown(90, () => now);
  assert.match(countdown.label(), /1 phút 30 giây/);
  now = 90_000;
  assert.equal(countdown.label(), null, "xong rồi thì bỏ nhãn, nút trở lại bình thường");
});
