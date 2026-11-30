/**
 * F06 — Giới hạn tần suất gọi API cho các route Next.js dùng khoá của máy chủ.
 *
 * <p>Đây là bản tạm theo đúng §6.3 của spec: cho tới khi F07 đưa chat về backend
 * Spring, giới hạn nằm trong bộ nhớ của tiến trình Next. Hệ quả phải biết:
 * <ul>
 *   <li>Mỗi instance/lambda có bộ đếm riêng — chạy nhiều instance thì giới hạn
 *       bị nhân lên theo số instance.</li>
 *   <li>Khởi động lại (hoặc cold start trên Cloudflare) là mất hết bộ đếm.</li>
 * </ul>
 * Thuật toán cố ý giống {@code com.autocut.ratelimit.TokenBucket} bên Java để hai
 * bên cho cùng kết quả với cùng cấu hình.
 */

export interface ConsumeResult {
  allowed: boolean;
  remaining: number;
  resetEpochSeconds: number;
  retryAfterSeconds: number;
}

/**
 * Sai số cho phép khi so token với capacity. Phép chia số thực khiến "chờ đúng
 * một cửa sổ" có thể ra 0.9999999999999999 token, và thiếu 1e-16 không được phép
 * biến một lượt hợp lệ thành bị chặn.
 */
const EPSILON = 1e-9;

/** Bucket nạp token liên tục theo tốc độ capacity/windowMs. */
export class TokenBucket {
  private readonly capacity: number;
  private readonly windowMs: number;
  private readonly now: () => number;

  private tokens: number;
  private lastRefillMs: number;
  private lastUsedMs: number;

  constructor(capacity: number, windowMs: number, now: () => number = Date.now) {
    if (!Number.isFinite(capacity) || capacity <= 0) {
      throw new Error(`capacity phải > 0, nhận: ${capacity}`);
    }
    if (!Number.isFinite(windowMs) || windowMs <= 0) {
      throw new Error(`windowMs phải > 0, nhận: ${windowMs}`);
    }
    this.capacity = capacity;
    this.windowMs = windowMs;
    this.now = now;
    this.tokens = capacity;
    this.lastRefillMs = now();
    this.lastUsedMs = this.lastRefillMs;
  }

  /** Xin một lượt. Bị từ chối thì KHÔNG trừ thêm token (FR-6). */
  tryConsume(): ConsumeResult {
    this.refill();
    const nowMs = this.now();
    this.lastUsedMs = nowMs;

    if (this.tokens < 1) {
      const msToNext = this.msUntilNextToken();
      return {
        allowed: false,
        remaining: 0,
        resetEpochSeconds: this.secondsUntilFull(nowMs),
        retryAfterSeconds: Math.max(1, Math.ceil(msToNext / 1000)),
      };
    }

    this.tokens -= 1;
    return {
      allowed: true,
      remaining: Math.floor(this.tokens),
      resetEpochSeconds: this.secondsUntilFull(nowMs),
      retryAfterSeconds: 0,
    };
  }

  remaining(): number {
    this.refill();
    return Math.floor(this.tokens);
  }

  idleMs(nowMs: number = this.now()): number {
    return nowMs - this.lastUsedMs;
  }

  private refill(): void {
    const nowMs = this.now();
    const elapsed = nowMs - this.lastRefillMs;
    if (elapsed <= 0) return;
    const perMs = this.capacity / this.windowMs;
    this.tokens = Math.min(this.capacity, this.tokens + elapsed * perMs);
    // Chờ đúng một cửa sổ trọn vẹn thì phải đầy lại, nhưng phép chia số thực có
    // thể ra 0.9999999999999999 — thiếu 1e-16 mà vẫn bị coi là chưa đủ 1 lượt.
    if (this.capacity - this.tokens < EPSILON) {
      this.tokens = this.capacity;
    }
    this.lastRefillMs = nowMs;
  }

  private msUntilNextToken(): number {
    const missing = 1 - this.tokens;
    if (missing <= 0) return 0;
    const perMs = this.capacity / this.windowMs;
    return missing / perMs;
  }

  private secondsUntilFull(nowMs: number): number {
    const missing = this.capacity - this.tokens;
    if (missing <= 0) return Math.floor(nowMs / 1000);
    const perMs = this.capacity / this.windowMs;
    return Math.floor(nowMs / 1000) + Math.ceil(missing / perMs / 1000);
  }
}

export interface RateLimiterOptions {
  capacity: number;
  windowMs: number;
  now?: () => number;
  /** Bucket rảnh quá ngưỡng này thì bị dọn. Mặc định 10 phút (FR-7). */
  idleMs?: number;
  /** Trần số bucket. Mặc định 5.000 cho một tiến trình Next. */
  maxBuckets?: number;
}

/** Giữ nhiều bucket theo khoá, tự dọn bucket rảnh và giữ trần bộ nhớ. */
export class RateLimiter {
  private readonly buckets = new Map<string, TokenBucket>();
  private readonly capacity: number;
  private readonly windowMs: number;
  private readonly now: () => number;
  private readonly idleMs: number;
  private readonly maxBuckets: number;

  constructor(opts: RateLimiterOptions) {
    this.capacity = opts.capacity;
    this.windowMs = opts.windowMs;
    this.now = opts.now ?? Date.now;
    this.idleMs = opts.idleMs ?? 600_000;
    this.maxBuckets = opts.maxBuckets ?? 5_000;
  }

  tryConsume(key: string): ConsumeResult {
    let bucket = this.buckets.get(key);
    if (!bucket) {
      if (this.buckets.size >= this.maxBuckets) {
        this.evictLru();
      }
      bucket = new TokenBucket(this.capacity, this.windowMs, this.now);
      this.buckets.set(key, bucket);
    }
    return bucket.tryConsume();
  }

  /** Dọn bucket rảnh quá ngưỡng. Trả về số bucket đã xoá. */
  evictIdle(): number {
    const nowMs = this.now();
    // Dùng forEach thay vì for..of vì tsconfig của dự án không bật
    // downlevelIteration; for..of trên Map sẽ không biên dịch được.
    const stale: string[] = [];
    this.buckets.forEach((bucket, key) => {
      if (bucket.idleMs(nowMs) > this.idleMs) stale.push(key);
    });
    stale.forEach((key) => this.buckets.delete(key));
    return stale.length;
  }

  size(): number {
    return this.buckets.size;
  }

  has(key: string): boolean {
    return this.buckets.has(key);
  }

  clear(): void {
    this.buckets.clear();
  }

  /** Đuổi bucket lâu không dùng nhất khi chạm trần. */
  private evictLru(): void {
    const nowMs = this.now();
    let oldestKey: string | null = null;
    let oldestIdle = -1;
    this.buckets.forEach((bucket, key) => {
      const idle = bucket.idleMs(nowMs);
      if (idle > oldestIdle) {
        oldestIdle = idle;
        oldestKey = key;
      }
    });
    if (oldestKey !== null) {
      this.buckets.delete(oldestKey);
    }
  }
}

// --------------------------------------------------------------- cấu hình nhóm

export interface GroupConfig {
  capacity: number;
  windowMs: number;
}

const MINUTE = 60_000;
const HOUR = 3_600_000;

/**
 * Giới hạn cho hai nhóm đang mở trên Next. Chỉ khai báo nhóm thật sự được route
 * dùng — khai báo nhóm không tồn tại là bẫy cho người đọc sau này.
 */
export const RATE_LIMIT_GROUPS: Record<string, GroupConfig> = {
  /** FR-1: chat 30/phút. Hạn mức ngày 300 chưa áp được ở đây vì bộ đếm mất khi restart. */
  chat: { capacity: 30, windowMs: MINUTE },
  /** Whisper tốn tiền thật và chạy ffmpeg nặng, nên chặt hơn chat. */
  groq: { capacity: 10, windowMs: HOUR },
};

/** Bật/tắt bằng biến môi trường, khớp AC-6 của spec. */
function isEnabled(): boolean {
  const raw = process.env.AUTOCUT_RATELIMIT_ENABLED;
  return raw === undefined ? true : raw !== "false";
}

/**
 * Tin X-Forwarded-For chỉ khi triển khai thật sự sau proxy tin cậy (AC-5).
 * Mặc định KHÔNG tin, vì tin mà cấu hình sai thì kẻ tấn công tự chọn IP của mình
 * và vượt giới hạn bằng cách đổi header.
 *
 * <p>Ngoại lệ: trên Cloudflare Workers, biên Cloudflare ghi đè {@code
 * cf-connecting-ip} nên client không giả được — tin header đó là đúng, và không
 * tin thì mọi người dùng chung một bucket "unknown" và bị chặn oan.
 */
function trustsProxy(): boolean {
  if (process.env.AUTOCUT_TRUST_PROXY === "true") return true;
  return isCloudflareWorkers();
}

/** Cloudflare Workers đặt userAgent này; Node bình thường không có. */
function isCloudflareWorkers(): boolean {
  const nav = (globalThis as { navigator?: { userAgent?: string } }).navigator;
  return nav?.userAgent === "Cloudflare-Workers";
}

const limiters = new Map<string, RateLimiter>();

/**
 * Lấy (hoặc tạo) limiter cho một nhóm. Đồng hồ của lần gọi đầu tiên được giữ lại
 * cho cả nhóm — nếu tạo mới mỗi lần gọi thì bộ đếm sẽ reset và giới hạn vô hiệu.
 */
function limiterFor(group: string, config: GroupConfig, now?: () => number): RateLimiter {
  let limiter = limiters.get(group);
  if (!limiter) {
    limiter = new RateLimiter({
      capacity: config.capacity,
      windowMs: config.windowMs,
      now,
    });
    limiters.set(group, limiter);
  }
  return limiter;
}

/** Xoá toàn bộ bộ đếm. Chỉ dùng trong test. */
export function resetRateLimits(): void {
  limiters.clear();
}

// --------------------------------------------------------------------- lấy IP

export function resolveClientIp(
  headers: Headers,
  remoteAddr: string | null | undefined,
  opts: { trustProxy: boolean }
): string {
  // Khi ĐÃ tin proxy thì remoteAddr chính là IP của proxy (vd 10.0.0.1), không
  // phải IP người dùng — ưu tiên nó sẽ gộp cả lớp học vào một bucket. Nên khi
  // tin proxy phải đọc header trước, và chỉ rơi về remoteAddr khi không có header.
  if (opts.trustProxy) {
    // Cloudflare ghi đè cf-connecting-ip ở biên nên client không giả được header này.
    const cf = headers.get("cf-connecting-ip");
    if (cf?.trim()) return cf.trim();

    const real = headers.get("x-real-ip");
    if (real?.trim()) return real.trim();

    // "client, proxy1, proxy2" — IP gốc là phần tử đầu tiên không rỗng.
    const forwarded = headers.get("x-forwarded-for");
    if (forwarded) {
      for (const part of forwarded.split(",")) {
        const candidate = part.trim();
        if (candidate) return candidate;
      }
    }
  }

  // Không tin proxy: chỉ dùng địa chỉ tầng vận chuyển, bỏ qua mọi header để
  // client không tự chọn IP của mình (AC-5).
  const socket = remoteAddr?.trim();
  if (socket) return socket;

  // Không xác định được IP thì gom vào một khoá chung, và ghi cảnh báo để người
  // vận hành biết cấu hình proxy đang thiếu.
  if (opts.trustProxy) {
    console.warn(
      "[ratelimit] Không xác định được IP người gọi: thiếu header proxy và không có remoteAddr. " +
        "Mọi request đang dùng chung một bucket."
    );
  }
  return "unknown";
}

/**
 * Lấy IP của người gọi cho một route handler Next.
 *
 * <p>Next 14 **không** đưa địa chỉ socket vào route handler ({@code req.ip} chỉ
 * có trên Vercel), nên khi tự chạy Node phía sau nginx/Apache thì bắt buộc phải
 * đặt {@code AUTOCUT_TRUST_PROXY=true} — nếu không mọi request sẽ mang khoá
 * {@code "unknown"} và dùng chung một bucket. Trên Cloudflare Workers thì
 * {@code cf-connecting-ip} được biên ghi đè nên tự tin được.
 */
export function clientIpFor(req: {
  headers: Headers;
  ip?: string | null;
}): string {
  return resolveClientIp(req.headers, req.ip, { trustProxy: trustsProxy() });
}

// ------------------------------------------------------------------ điểm gọi

export interface CheckOptions {
  group: string;
  ip: string;
  capacity?: number;
  windowMs?: number;
  enabled?: boolean;
  now?: () => number;
}

export interface CheckResult {
  allowed: boolean;
  headers: Record<string, string>;
  retryAfterSeconds: number;
  remaining: number;
}

/**
 * Kiểm tra một lượt gọi. Trả header cần gắn kèm theo FR-2 và số giây phải chờ
 * theo FR-3.
 */
export function checkRateLimit(opts: CheckOptions): CheckResult {
  const enabled = opts.enabled ?? isEnabled();
  if (!enabled) {
    return { allowed: true, headers: {}, retryAfterSeconds: 0, remaining: 0 };
  }

  const config =
    opts.capacity && opts.windowMs
      ? { capacity: opts.capacity, windowMs: opts.windowMs }
      : RATE_LIMIT_GROUPS[opts.group];

  if (!config) {
    throw new Error(`Nhóm rate limit chưa khai báo: ${opts.group}`);
  }

  const limiter = limiterFor(opts.group, config, opts.now);

  const result = limiter.tryConsume(`${opts.group}:${opts.ip}`);

  return {
    allowed: result.allowed,
    remaining: result.remaining,
    retryAfterSeconds: result.retryAfterSeconds,
    headers: {
      "X-RateLimit-Limit": String(config.capacity),
      "X-RateLimit-Remaining": String(result.remaining),
      "X-RateLimit-Reset": String(result.resetEpochSeconds),
    },
  };
}
