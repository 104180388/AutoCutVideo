/**
 * F06 §6.5 — Hiển thị thông báo khi bị giới hạn tần suất.
 *
 * <p>Ba yêu cầu của spec:
 * <ul>
 *   <li>Gặp 429 thì hiện thông báo tiếng Việt lấy từ máy chủ, <b>không tự thử lại</b>.</li>
 *   <li>Nút "Phân tích AI" bị vô hiệu trong khi chờ, có đếm ngược.</li>
 *   <li>Ô chat hiện tin nhắn hệ thống "Bạn đã gửi quá nhiều tin nhắn, vui lòng chờ …".</li>
 * </ul>
 */

export interface RateLimitError {
  code: string;
  message: string;
  group?: string;
  retryAfterSeconds: number;
}

/**
 * Tên sự kiện phát ra khi bị giới hạn. Đặt ở đây (không đặt trong http.ts) để
 * component chỉ cần import module thuần này, không kéo theo toàn bộ tầng auth.
 */
export const RATE_LIMITED_EVENT = "autocut:ratelimited";

/** Body lỗi backend Spring trả theo FR-3. */
interface SpringErrorBody {
  error?: {
    code?: string;
    message?: string;
    details?: { group?: string; retryAfterSeconds?: number };
  };
}

/** Body lỗi thô của route Next (chỉ có chuỗi error). */
interface NextErrorBody {
  error?: string;
}

const FALLBACK_MESSAGE = "Bạn đã gửi quá nhiều yêu cầu. Vui lòng chờ một lát rồi thử lại.";

/**
 * Đọc lỗi 429 từ status + body + header Retry-After.
 *
 * <p>Trả {@code null} khi status không phải 429, để chỗ gọi phân biệt được "bị
 * giới hạn" với lỗi thường — hai thứ cần hiển thị khác nhau.
 */
export function parseRateLimitError(
  status: number,
  body: unknown,
  retryAfterHeader: string | null | undefined
): RateLimitError | null {
  if (status !== 429) {
    return null;
  }

  const headerSeconds = parsePositiveInt(retryAfterHeader);

  // Dạng FR-3 của backend Spring: error là object có details.
  const spring = body as SpringErrorBody | null;
  if (spring?.error && typeof spring.error === "object") {
    const details = spring.error.details;
    return {
      code: spring.error.code ?? "RATE_LIMITED",
      message: spring.error.message ?? FALLBACK_MESSAGE,
      group: details?.group,
      retryAfterSeconds: details?.retryAfterSeconds ?? headerSeconds ?? 60,
    };
  }

  // Dạng của route Next: error là chuỗi.
  const next = body as NextErrorBody | null;
  if (next && typeof next.error === "string") {
    return {
      code: "RATE_LIMITED",
      message: next.error,
      retryAfterSeconds: headerSeconds ?? 60,
    };
  }

  return {
    code: "RATE_LIMITED",
    message: FALLBACK_MESSAGE,
    retryAfterSeconds: headerSeconds ?? 60,
  };
}

/** Đọc 429 từ một Response: body có thể là JSON, có thể không. */
export async function readRateLimitError(res: Response): Promise<RateLimitError | null> {
  if (res.status !== 429) {
    return null;
  }
  let body: unknown = null;
  try {
    body = await res.clone().json();
  } catch {
    try {
      const text = await res.clone().text();
      body = text ? { error: text } : null;
    } catch {
      body = null;
    }
  }
  return parseRateLimitError(res.status, body, res.headers.get("Retry-After"));
}

function parsePositiveInt(raw: string | null | undefined): number | null {
  if (raw === null || raw === undefined) return null;
  const n = Number.parseInt(raw.trim(), 10);
  return Number.isFinite(n) && n > 0 ? n : null;
}

/**
 * "30 giây" / "23 phút" / "1 giờ 5 phút" — cùng cách nói với backend để thông
 * báo hai bên khớp nhau.
 */
export function describeRetryAfter(seconds: number): string {
  const s = Math.max(1, Math.floor(seconds));
  if (s < 60) return `${s} giây`;
  if (s < 3600) {
    const m = Math.floor(s / 60);
    const rest = s % 60;
    return rest === 0 ? `${m} phút` : `${m} phút ${rest} giây`;
  }
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  return m === 0 ? `${h} giờ` : `${h} giờ ${m} phút`;
}

export interface RetryCountdown {
  /** Số giây còn lại, làm tròn LÊN, không bao giờ âm. */
  remaining(): number;
  isDone(): boolean;
  /** Nhãn cho nút, {@code null} khi đã hết giờ. */
  label(): string | null;
}

/**
 * Đếm ngược để vô hiệu nút trong lúc chờ.
 *
 * <p>Làm tròn LÊN: nếu còn 0,5 giây mà hiện 0 thì người dùng bấm vào nút vừa hiện
 * số 0 và bị 429 thêm lần nữa.
 */
export function createRetryCountdown(
  seconds: number,
  now: () => number = Date.now
): RetryCountdown {
  const startedAt = now();
  const totalMs = Math.max(0, seconds) * 1000;

  const remaining = () => {
    const elapsed = now() - startedAt;
    const left = totalMs - elapsed;
    if (left <= 0) return 0;
    return Math.ceil(left / 1000);
  };

  return {
    remaining,
    isDone: () => remaining() === 0,
    label: () => {
      const left = remaining();
      return left === 0 ? null : `Chờ ${describeRetryAfter(left)}`;
    },
  };
}
