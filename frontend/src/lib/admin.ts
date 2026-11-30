import type { User } from "@/types";
import { BACKEND_ORIGIN, apiFetch } from "./http.ts";

export type SystemRole = "ADMIN" | "INSTRUCTOR" | "EDITOR" | "VIEWER";

export interface AdminRoleOption {
  value: SystemRole;
  label: string;
  description: string;
}

export const ADMIN_ROLE_OPTIONS: readonly AdminRoleOption[] = [
  {
    value: "ADMIN",
    label: "Quản trị viên (ADMIN)",
    description: "Toàn quyền quản lý người dùng, phân quyền và khóa API AI",
  },
  {
    value: "INSTRUCTOR",
    label: "Giảng viên (INSTRUCTOR)",
    description: "Tải lên, phân tích AI, biên tập và chia sẻ bài giảng",
  },
  {
    value: "EDITOR",
    label: "Biên tập viên (EDITOR)",
    description: "Chỉnh sửa phân đoạn và xuất video được cấp quyền",
  },
  {
    value: "VIEWER",
    label: "Người xem (VIEWER)",
    description: "Chỉ xem và tải clip bài giảng được chia sẻ",
  },
];

export interface AdminUserItem {
  id: number | string;
  email: string;
  full_name?: string;
  role: string;
  is_active?: boolean;
  storage_used_bytes?: number;
  storage_limit_bytes?: number;
  last_login_at?: string | null;
  created_at?: string | null;
}

export interface AiProviderKeyStatus {
  provider: "groq" | "gemini" | "openai" | "anthropic" | string;
  displayName: string;
  source: "DATABASE" | "ENV" | "NONE" | string;
  keyHint: string;
  defaultModel: string;
  lastTestOk?: boolean | null;
  lastTestedAt?: string | null;
  configured: boolean;
}

export interface PublicAiProviderItem {
  provider: string;
  chatModelId: "groq" | "gemini" | "chatgpt" | "claude" | string;
  displayName: string;
  available: boolean;
  defaultModel: string;
}

export interface SendAiChatParams {
  messages: Array<{ role: "user" | "assistant" | "system"; content: string }>;
  model: "groq" | "gemini" | "chatgpt" | "claude" | string;
  videoContext?: {
    videoTitle?: string;
    lesson?: string;
    totalDuration?: number;
    segments?: Array<{ id: string; topic: string; start: number; end: number }>;
    transcript?: Array<{ id: string; text: string; start: number; end: number }>;
  };
}

export function isAdminUser(user?: Pick<User, "role"> | null): boolean {
  return (user?.role || "").trim().toUpperCase() === "ADMIN";
}

export function formatBytesCompact(bytes?: number): string {
  const safe = typeof bytes === "number" && Number.isFinite(bytes) && bytes > 0 ? bytes : 0;
  if (safe === 0) return "0 MB";
  const gb = 1024 * 1024 * 1024;
  if (safe >= gb) {
    return `${(safe / gb).toFixed(1)} GB`;
  }
  const mb = Math.max(1, Math.round(safe / (1024 * 1024)));
  return `${mb} MB`;
}

export function filterAdminUsers(
  users: AdminUserItem[],
  query: string,
  roleFilter: string
): AdminUserItem[] {
  const needle = (query || "").trim().toLowerCase();
  const normalizedFilter = (roleFilter || "ALL").trim().toUpperCase();

  return (users || []).filter((user) => {
    const userRole = (user.role || "").trim().toUpperCase();
    if (normalizedFilter !== "ALL" && userRole !== normalizedFilter) {
      return false;
    }
    if (!needle) return true;
    const email = (user.email || "").toLowerCase();
    const name = (user.full_name || "").toLowerCase();
    return email.includes(needle) || name.includes(needle);
  });
}

async function parseErrorMessage(res: Response, fallback: string): Promise<string> {
  try {
    const json = (await res.json()) as {
      error?: string | { message?: string };
      message?: string;
    };
    if (typeof json.error === "object" && json.error?.message) {
      return json.error.message;
    }
    if (typeof json.error === "string" && json.error.trim()) {
      return json.error;
    }
    if (typeof json.message === "string" && json.message.trim()) {
      return json.message;
    }
  } catch {
    // ignore parse failure
  }
  return `${fallback} (HTTP ${res.status})`;
}

export async function fetchAdminUsers(): Promise<{
  ok: boolean;
  users: AdminUserItem[];
  error?: string;
}> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/admin/users`, {
      method: "GET",
    });
    if (!res.ok) {
      return {
        ok: false,
        users: [],
        error: await parseErrorMessage(res, "Không thể tải danh sách người dùng"),
      };
    }
    const json = (await res.json()) as { users?: AdminUserItem[] };
    return { ok: true, users: Array.isArray(json.users) ? json.users : [] };
  } catch (err) {
    return {
      ok: false,
      users: [],
      error: err instanceof Error ? err.message : "Lỗi kết nối máy chủ",
    };
  }
}

export async function updateAdminUserRole(
  userId: number | string,
  role: SystemRole | string
): Promise<{
  ok: boolean;
  user?: AdminUserItem;
  error?: string;
}> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/admin/users/${encodeURIComponent(String(userId))}/role`, {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ role }),
    });
    if (!res.ok) {
      return {
        ok: false,
        error: await parseErrorMessage(res, "Không thể cập nhật vai trò người dùng"),
      };
    }
    const json = (await res.json()) as { user?: AdminUserItem };
    return { ok: true, user: json.user };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Lỗi kết nối máy chủ",
    };
  }
}

export async function fetchAdminAiKeys(): Promise<{
  ok: boolean;
  canPersistToDb: boolean;
  providers: AiProviderKeyStatus[];
  error?: string;
}> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/admin/ai-keys`, {
      method: "GET",
    });
    if (!res.ok) {
      return {
        ok: false,
        canPersistToDb: false,
        providers: [],
        error: await parseErrorMessage(res, "Không thể tải cấu hình API key AI"),
      };
    }
    const json = (await res.json()) as {
      canPersistToDb?: boolean;
      providers?: AiProviderKeyStatus[];
    };
    return {
      ok: true,
      canPersistToDb: Boolean(json.canPersistToDb),
      providers: Array.isArray(json.providers) ? json.providers : [],
    };
  } catch (err) {
    return {
      ok: false,
      canPersistToDb: false,
      providers: [],
      error: err instanceof Error ? err.message : "Lỗi kết nối máy chủ",
    };
  }
}

export async function saveAdminAiKey(
  provider: string,
  apiKey: string,
  defaultModel?: string
): Promise<{
  ok: boolean;
  provider?: AiProviderKeyStatus;
  error?: string;
}> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/admin/ai-keys/${encodeURIComponent(provider)}`, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        apiKey: apiKey.trim(),
        ...(defaultModel && defaultModel.trim() ? { defaultModel: defaultModel.trim() } : {}),
      }),
    });
    if (!res.ok) {
      return {
        ok: false,
        error: await parseErrorMessage(res, "Không thể lưu API key"),
      };
    }
    const json = (await res.json()) as { provider?: AiProviderKeyStatus };
    return { ok: true, provider: json.provider };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Lỗi kết nối máy chủ",
    };
  }
}

export async function deleteAdminAiKey(provider: string): Promise<{
  ok: boolean;
  provider?: AiProviderKeyStatus;
  error?: string;
}> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/admin/ai-keys/${encodeURIComponent(provider)}`, {
      method: "DELETE",
    });
    if (!res.ok) {
      return {
        ok: false,
        error: await parseErrorMessage(res, "Không thể gỡ API key đã lưu"),
      };
    }
    const json = (await res.json()) as { provider?: AiProviderKeyStatus };
    return { ok: true, provider: json.provider };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Lỗi kết nối máy chủ",
    };
  }
}

export async function testAdminAiKey(
  provider: string,
  candidateApiKey?: string
): Promise<{
  ok: boolean;
  message: string;
  testedAt?: string;
}> {
  try {
    const payload =
      candidateApiKey && candidateApiKey.trim()
        ? { apiKey: candidateApiKey.trim() }
        : {};
    const res = await apiFetch(
      `${BACKEND_ORIGIN}/api/v1/admin/ai-keys/${encodeURIComponent(provider)}/test`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      }
    );
    if (!res.ok) {
      return {
        ok: false,
        message: await parseErrorMessage(res, "Không thể kiểm tra API key"),
      };
    }
    const json = (await res.json()) as {
      ok?: boolean;
      message?: string;
      testedAt?: string;
    };
    return {
      ok: Boolean(json.ok),
      message: json.message || (json.ok ? "API key hợp lệ." : "API key không hợp lệ."),
      testedAt: json.testedAt,
    };
  } catch (err) {
    return {
      ok: false,
      message: err instanceof Error ? err.message : "Lỗi kết nối khi kiểm tra key",
    };
  }
}

export async function fetchAvailableAiProviders(): Promise<PublicAiProviderItem[]> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/ai/providers`, {
      method: "GET",
    });
    if (!res.ok) return [];
    const json = (await res.json()) as { providers?: PublicAiProviderItem[] };
    return Array.isArray(json.providers) ? json.providers : [];
  } catch {
    return [];
  }
}

export async function sendAiChatBackend(params: SendAiChatParams): Promise<{
  ok: boolean;
  reply?: string;
  model?: string;
  provider?: string;
  missingKey?: boolean;
  error?: string;
}> {
  try {
    const res = await apiFetch(`${BACKEND_ORIGIN}/api/v1/ai/chat`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        messages: params.messages,
        model: params.model,
        videoContext: params.videoContext,
      }),
    });
    if (!res.ok) {
      return {
        ok: false,
        error: await parseErrorMessage(res, "Không thể kết nối trợ lý AI"),
      };
    }
    const json = (await res.json()) as {
      reply?: string;
      model?: string;
      provider?: string;
      missingKey?: boolean;
    };
    return {
      ok: true,
      reply: json.reply,
      model: json.model,
      provider: json.provider,
      missingKey: Boolean(json.missingKey),
    };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Lỗi kết nối tới backend AI",
    };
  }
}
