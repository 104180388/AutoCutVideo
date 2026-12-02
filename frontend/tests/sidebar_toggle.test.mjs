import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import {
  SIDEBAR_RAIL_VISIBLE_KEY,
  LIBRARY_COLUMN_VISIBLE_KEY,
  loadSidebarVisibility,
  saveSidebarVisibility,
} from "../src/lib/sidebarVisibility.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");

test("loadSidebarVisibility và saveSidebarVisibility lưu độc lập hai trạng thái và chịu lỗi storage", () => {
  const store = new Map();
  const mockStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
  };

  assert.deepEqual(loadSidebarVisibility(mockStorage), {
    sidebarVisible: true,
    libraryVisible: true,
  });

  saveSidebarVisibility("sidebar", false, mockStorage);
  assert.equal(store.get(SIDEBAR_RAIL_VISIBLE_KEY), "false");
  assert.deepEqual(loadSidebarVisibility(mockStorage), {
    sidebarVisible: false,
    libraryVisible: true,
  });

  saveSidebarVisibility("library", false, mockStorage);
  assert.equal(store.get(LIBRARY_COLUMN_VISIBLE_KEY), "false");
  assert.deepEqual(loadSidebarVisibility(mockStorage), {
    sidebarVisible: false,
    libraryVisible: false,
  });

  saveSidebarVisibility("sidebar", true, mockStorage);
  assert.deepEqual(loadSidebarVisibility(mockStorage), {
    sidebarVisible: true,
    libraryVisible: false,
  });

  // Fallback an toàn khi storage bị chặn hoặc ném lỗi
  assert.deepEqual(
    loadSidebarVisibility({
      getItem: () => {
        throw new Error("QuotaExceeded");
      },
    }),
    { sidebarVisible: true, libraryVisible: true }
  );
});

test("StudioSidebar, VideoLibraryColumn, StudioHeader và page.tsx gắn nút ẩn/hiện cho cả 2 sidebar", () => {
  const sidebarSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/StudioSidebar.tsx"),
    "utf-8"
  );
  assert.ok(sidebarSrc.includes("isVisible"), "StudioSidebar phải nhận prop isVisible");
  assert.ok(sidebarSrc.includes("onToggleVisibility"), "StudioSidebar phải có prop onToggleVisibility");
  assert.ok(sidebarSrc.includes("aria-hidden"), "StudioSidebar phải gắn aria-hidden khi ẩn");

  const librarySrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/VideoLibraryColumn.tsx"),
    "utf-8"
  );
  assert.ok(librarySrc.includes("isVisible"), "VideoLibraryColumn phải nhận prop isVisible");
  assert.ok(librarySrc.includes("onToggleVisibility"), "VideoLibraryColumn phải có prop onToggleVisibility");
  assert.ok(librarySrc.includes("aria-hidden"), "VideoLibraryColumn phải gắn aria-hidden khi ẩn");

  const headerSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/StudioHeader.tsx"),
    "utf-8"
  );
  assert.ok(headerSrc.includes("onToggleSidebar"), "StudioHeader phải có nút điều khiển ẩn/hiện thanh Sidebar");
  assert.ok(headerSrc.includes("onToggleLibrary"), "StudioHeader phải có nút điều khiển ẩn/hiện cột Thư viện");
  assert.ok(headerSrc.includes("aria-expanded"), "Nút điều khiển trên StudioHeader phải có aria-expanded");

  const pageSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/app/page.tsx"),
    "utf-8"
  );
  assert.ok(pageSrc.includes("loadSidebarVisibility"), "page.tsx phải đồng bộ trạng thái sidebar qua helper");
  assert.ok(pageSrc.includes("saveSidebarVisibility"), "page.tsx phải lưu trạng thái ẩn/hiện sidebar");
});
