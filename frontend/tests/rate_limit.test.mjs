import test from "node:test";
import assert from "node:assert/strict";
import {
  TokenBucket,
  RateLimiter,
  resolveClientIp,
  checkRateLimit,
  resetRateLimits,
} from "../src/lib/rateLimit.ts";

// ---------------------------------------------------------------- TokenBucket

test("TokenBucket: dùng hết capacity thì lần sau bị từ chối", () => {
  let now = 0;
  const bucket = new TokenBucket(3, 60_000, () => now);

  for (let i = 0; i < 3; i++) {
    const r = bucket.tryConsume();
    assert.equal(r.allowed, true, `lần ${i + 1} phải được phép`);
    assert.equal(r.remaining, 2 - i);
  }

  const denied = bucket.tryConsume();
  assert.equal(denied.allowed, false);
  assert.equal(denied.remaining, 0);
  assert.ok(denied.retryAfterSeconds >= 1, "phải trả Retry-After >= 1");
});

test("TokenBucket: bị từ chối không trừ thêm token (FR-6)", () => {
  let now = 0;
  const bucket = new TokenBucket(1, 3_600_000, () => now);

  assert.equal(bucket.tryConsume().allowed, true);
  for (let i = 0; i < 100; i++) {
    assert.equal(bucket.tryConsume().allowed, false);
  }

  now += 3_600_000;
  const r = bucket.tryConsume();
  assert.equal(r.allowed, true, "sau 1 giờ phải có lại đúng 1 lượt");
  assert.equal(r.remaining, 0);
});

test("TokenBucket: nạp lại liên tục, không theo cửa sổ cứng", () => {
  let now = 0;
  const bucket = new TokenBucket(10, 60_000, () => now);

  for (let i = 0; i < 10; i++) bucket.tryConsume();
  assert.equal(bucket.tryConsume().allowed, false);

  now += 30_000; // nửa cửa sổ
  for (let i = 0; i < 5; i++) {
    assert.equal(bucket.tryConsume().allowed, true, `lượt ${i + 1} sau khi nạp nửa`);
  }
  assert.equal(bucket.tryConsume().allowed, false, "chỉ được nạp đúng 5 lượt");
});

test("TokenBucket: chờ rất lâu cũng không vượt capacity", () => {
  let now = 0;
  const bucket = new TokenBucket(5, 60_000, () => now);
  now += 86_400_000 * 30;

  const r = bucket.tryConsume();
  assert.equal(r.allowed, true);
  assert.equal(r.remaining, 4, "chờ 30 ngày vẫn chỉ có 5 lượt");
});

// --------------------------------------------------------------- RateLimiter

test("RateLimiter: mỗi khoá một bucket riêng (AC-2)", () => {
  const limiter = new RateLimiter({ capacity: 1, windowMs: 60_000 });

  assert.equal(limiter.tryConsume("chat:1.1.1.1").allowed, true);
  assert.equal(limiter.tryConsume("chat:1.1.1.1").allowed, false);
  assert.equal(limiter.tryConsume("chat:2.2.2.2").allowed, true, "IP khác phải được phép");
});

test("RateLimiter: cùng IP nhưng khác nhóm không ảnh hưởng nhau (AC-3)", () => {
  const limiter = new RateLimiter({ capacity: 2, windowMs: 60_000 });

  limiter.tryConsume("login:9.9.9.9");
  limiter.tryConsume("login:9.9.9.9");
  assert.equal(limiter.tryConsume("login:9.9.9.9").allowed, false, "login phải cạn");

  assert.equal(limiter.tryConsume("refresh:9.9.9.9").allowed, true, "refresh khác nhóm");
});

test("RateLimiter: dọn bucket rảnh quá 10 phút (FR-7)", () => {
  let now = 0;
  const limiter = new RateLimiter({ capacity: 5, windowMs: 60_000, now: () => now, idleMs: 600_000 });

  limiter.tryConsume("chat:a");
  limiter.tryConsume("chat:b");
  assert.equal(limiter.size(), 2);

  now += 600_001;
  const removed = limiter.evictIdle();
  assert.equal(removed, 2, "cả hai bucket đều rảnh quá 10 phút");
  assert.equal(limiter.size(), 0);
});

test("RateLimiter: không vượt trần số bucket, đuổi cái cũ nhất (LRU)", () => {
  let now = 0;
  const limiter = new RateLimiter({ capacity: 5, windowMs: 60_000, now: () => now, maxBuckets: 3 });

  for (let i = 0; i < 3; i++) {
    now += 10;
    limiter.tryConsume(`chat:${i}`);
  }
  assert.equal(limiter.size(), 3);

  now += 10;
  limiter.tryConsume("chat:new");
  assert.equal(limiter.size(), 3, "phải giữ nguyên trần 3");
  assert.equal(limiter.has("chat:0"), false, "bucket cũ nhất bị đuổi");
  assert.equal(limiter.has("chat:new"), true);
});

// ------------------------------------------------------------------ lấy IP

test("resolveClientIp: tin X-Forwarded-For khi qua proxy tin cậy", () => {
  const headers = new Headers({ "x-forwarded-for": "1.2.3.4, 10.0.0.1" });
  const ip = resolveClientIp(headers, "10.0.0.1", { trustProxy: true });
  assert.equal(ip, "1.2.3.4", "lấy IP đầu tiên trong chuỗi");
});

test("resolveClientIp: KHÔNG tin X-Forwarded-For khi không có proxy tin cậy (AC-5)", () => {
  const headers = new Headers({ "x-forwarded-for": "1.2.3.4" });
  const ip = resolveClientIp(headers, "203.0.113.9", { trustProxy: false });
  assert.equal(ip, "203.0.113.9", "phải dùng remoteAddr, không bị giả IP");
});

test("resolveClientIp: header rỗng hoặc thiếu thì rơi về remoteAddr", () => {
  assert.equal(resolveClientIp(new Headers(), "203.0.113.9", { trustProxy: true }), "203.0.113.9");
  assert.equal(
    resolveClientIp(new Headers({ "x-forwarded-for": "   " }), "203.0.113.9", { trustProxy: true }),
    "203.0.113.9"
  );
});

test("resolveClientIp: chuỗi rác không làm lọt khoá rỗng", () => {
  const headers = new Headers({ "x-forwarded-for": ",,," });
  const ip = resolveClientIp(headers, "203.0.113.9", { trustProxy: true });
  assert.equal(ip, "203.0.113.9");
});

// ------------------------------------------------------- checkRateLimit tổng

test("checkRateLimit: trả header và Retry-After đúng FR-2/FR-3", () => {
  resetRateLimits();
  let now = 0;
  const opts = { group: "chat", ip: "5.5.5.5", capacity: 2, windowMs: 60_000, now: () => now };

  const first = checkRateLimit(opts);
  assert.equal(first.allowed, true);
  assert.equal(first.headers["X-RateLimit-Limit"], "2");
  assert.equal(first.headers["X-RateLimit-Remaining"], "1");
  assert.ok(Number(first.headers["X-RateLimit-Reset"]) > 0);

  const second = checkRateLimit(opts);
  assert.equal(second.allowed, true);
  assert.equal(second.headers["X-RateLimit-Remaining"], "0");

  const third = checkRateLimit(opts);
  assert.equal(third.allowed, false);
  assert.ok(third.retryAfterSeconds >= 1);
  assert.equal(third.headers["X-RateLimit-Remaining"], "0");
});

test("checkRateLimit: enabled=false thì luôn cho qua và không có header (AC-6)", () => {
  resetRateLimits();
  const opts = { group: "chat", ip: "6.6.6.6", capacity: 1, windowMs: 60_000, enabled: false };

  for (let i = 0; i < 10; i++) {
    const r = checkRateLimit(opts);
    assert.equal(r.allowed, true);
    assert.deepEqual(r.headers, {}, "không được gắn header rate limit");
  }
});
