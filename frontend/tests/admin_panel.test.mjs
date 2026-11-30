import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import {
  ADMIN_ROLE_OPTIONS,
  isAdminUser,
  filterAdminUsers,
  formatBytesCompact,
  fetchAdminUsers,
  updateAdminUserRole,
  fetchAdminAiKeys,
  saveAdminAiKey,
  deleteAdminAiKey,
  testAdminAiKey,
  sendAiChatBackend,
} from "../src/lib/admin.ts";
import { AUTH_API_BASE, setAccessToken } from "../src/lib/http.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");
const ADMIN_API_ORIGIN = AUTH_API_BASE.replace(/\/api\/v1\/auth$/, "");

test("isAdminUser, filterAdminUsers, formatBytesCompact và role options hoạt động chính xác", () => {
  assert.equal(isAdminUser({ role: "ADMIN" }), true);
  assert.equal(isAdminUser({ role: "admin" }), true);
  assert.equal(isAdminUser({ role: "INSTRUCTOR" }), false);
  assert.equal(isAdminUser(null), false);

  assert.deepEqual(
    ADMIN_ROLE_OPTIONS.map((r) => r.value),
    ["ADMIN", "INSTRUCTOR", "EDITOR", "VIEWER"]
  );

  const sampleUsers = [
    { id: 1, email: "admin@autocut.ai", full_name: "Quản trị", role: "ADMIN", is_active: true },
    { id: 2, email: "gv@autocut.ai", full_name: "Nguyễn Văn A", role: "INSTRUCTOR", is_active: true },
    { id: 3, email: "ed@autocut.ai", full_name: "Biên tập viên", role: "EDITOR", is_active: true },
  ];
  assert.equal(filterAdminUsers(sampleUsers, "gv@", "ALL").length, 1);
  assert.equal(filterAdminUsers(sampleUsers, "", "EDITOR").length, 1);
  assert.equal(filterAdminUsers(sampleUsers, "nguyễn", "INSTRUCTOR").length, 1);

  assert.equal(formatBytesCompact(0), "0 MB");
  assert.equal(formatBytesCompact(512 * 1024 * 1024), "512 MB");
  assert.equal(formatBytesCompact(2147483648), "2.0 GB");
});

test("Admin API client gọi đúng endpoint bảo mật với Bearer JWT cho quản lý user và API key AI", async (t) => {
  const prevFetch = globalThis.fetch;
  setAccessToken("jwt-admin-token");
  t.after(() => {
    setAccessToken(null);
    globalThis.fetch = prevFetch;
  });

  const calls = [];
  globalThis.fetch = async (url, init) => {
    const authHeader = new Headers(init?.headers).get("Authorization");
    calls.push({
      url: String(url),
      method: init?.method || "GET",
      authHeader,
      body: init?.body ? JSON.parse(String(init.body)) : null,
    });

    if (String(url).endsWith("/api/v1/admin/users")) {
      return new Response(JSON.stringify({ users: [{ id: 5, email: "u5@autocut.ai", role: "INSTRUCTOR" }] }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }
    if (String(url).endsWith("/api/v1/admin/users/5/role")) {
      return new Response(
        JSON.stringify({ status: "SUCCESS", user: { id: 5, email: "u5@autocut.ai", role: "EDITOR" } }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (String(url).endsWith("/api/v1/admin/ai-keys")) {
      return new Response(
        JSON.stringify({
          canPersistToDb: true,
          providers: [{ provider: "gemini", source: "ENV", keyHint: "AIza…1234", configured: true }],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (String(url).endsWith("/api/v1/admin/ai-keys/gemini/test")) {
      return new Response(JSON.stringify({ ok: true, provider: "gemini", message: "OK" }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    }
    if (String(url).endsWith("/api/v1/admin/ai-keys/gemini")) {
      return new Response(
        JSON.stringify({
          status: "SUCCESS",
          provider: { provider: "gemini", source: "DATABASE", keyHint: "AIza…9999", configured: true },
        }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    if (String(url).endsWith("/api/v1/ai/chat")) {
      return new Response(
        JSON.stringify({ reply: "Xin chào từ backend AI", model: "gemini-2.5-flash", provider: "Google Gemini" }),
        { status: 200, headers: { "Content-Type": "application/json" } }
      );
    }
    return new Response("{}", { status: 404 });
  };

  const usersRes = await fetchAdminUsers();
  assert.equal(usersRes.ok, true);
  assert.equal(usersRes.users.length, 1);

  const roleRes = await updateAdminUserRole(5, "EDITOR");
  assert.equal(roleRes.ok, true);
  assert.equal(roleRes.user?.role, "EDITOR");

  const keysRes = await fetchAdminAiKeys();
  assert.equal(keysRes.ok, true);
  assert.equal(keysRes.canPersistToDb, true);

  const saveRes = await saveAdminAiKey("gemini", "AIzaWebKey9999", "gemini-2.5-flash");
  assert.equal(saveRes.ok, true);
  assert.equal(saveRes.provider?.source, "DATABASE");

  const testRes = await testAdminAiKey("gemini", "AIzaCandidate");
  assert.equal(testRes.ok, true);

  const delRes = await deleteAdminAiKey("gemini");
  assert.equal(delRes.ok, true);

  const chatRes = await sendAiChatBackend({
    messages: [{ role: "user", content: "Tóm tắt" }],
    model: "gemini",
  });
  assert.equal(chatRes.ok, true);
  assert.equal(chatRes.reply, "Xin chào từ backend AI");

  assert.equal(calls[0].url, `${ADMIN_API_ORIGIN}/api/v1/admin/users`);
  assert.equal(calls[0].authHeader, "Bearer jwt-admin-token");
  assert.equal(calls[1].method, "PATCH");
  assert.deepEqual(calls[1].body, { role: "EDITOR" });
  assert.equal(calls[3].method, "PUT");
  assert.deepEqual(calls[3].body, { apiKey: "AIzaWebKey9999", defaultModel: "gemini-2.5-flash" });
  assert.equal(calls[6].url, `${ADMIN_API_ORIGIN}/api/v1/ai/chat`);
  assert.equal("apiKey" in (calls[6].body || {}), false);
});

test("Giao diện StudioHeader, trang /admin và AiAssistantChatPanel gắn kết đầy đủ phân quyền Admin & key backend", () => {
  const headerSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/StudioHeader.tsx"),
    "utf-8"
  );
  assert.ok(headerSrc.includes("isAdminUser"), "StudioHeader phải kiểm tra quyền ADMIN trước khi hiện nút quản trị");
  assert.ok(headerSrc.includes("/admin"), "StudioHeader phải điều hướng tới trang /admin");

  const adminPagePath = path.join(FRONTEND_ROOT, "src/app/admin/page.tsx");
  assert.ok(fs.existsSync(adminPagePath), "Phải tồn tại route /admin tại frontend/src/app/admin/page.tsx");
  const adminPageSrc = fs.readFileSync(adminPagePath, "utf-8");
  assert.ok(adminPageSrc.includes("updateAdminUserRole"), "Trang /admin phải cho chỉnh sửa role user");
  assert.ok(adminPageSrc.includes("saveAdminAiKey"), "Trang /admin phải cho phép dán và lưu API key AI");

  const chatSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/AiAssistantChatPanel.tsx"),
    "utf-8"
  );
  assert.ok(chatSrc.includes("sendAiChatBackend"), "AiAssistantChatPanel phải gọi backend /api/v1/ai/chat");
});
