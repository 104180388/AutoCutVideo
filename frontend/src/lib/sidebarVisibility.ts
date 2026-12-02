export const SIDEBAR_RAIL_VISIBLE_KEY = "autocut_studio_sidebar_visible";
export const LIBRARY_COLUMN_VISIBLE_KEY = "autocut_studio_library_visible";

export type SidebarTarget = "sidebar" | "library";

export interface StorageLike {
  getItem?: (key: string) => string | null;
  setItem?: (key: string, value: string) => void;
}

export interface SidebarVisibilityState {
  sidebarVisible: boolean;
  libraryVisible: boolean;
}

function getDefaultStorage(): StorageLike | null {
  if (typeof window === "undefined") {
    return null;
  }
  try {
    return window.localStorage;
  } catch {
    return null;
  }
}

/** Đọc trạng thái ẩn/hiện của thanh Sidebar trái và cột Thư viện video (mặc định đều hiện). */
export function loadSidebarVisibility(storage?: StorageLike | null): SidebarVisibilityState {
  const target = storage === undefined ? getDefaultStorage() : storage;
  if (!target?.getItem) {
    return { sidebarVisible: true, libraryVisible: true };
  }
  try {
    return {
      sidebarVisible: target.getItem(SIDEBAR_RAIL_VISIBLE_KEY) !== "false",
      libraryVisible: target.getItem(LIBRARY_COLUMN_VISIBLE_KEY) !== "false",
    };
  } catch {
    return { sidebarVisible: true, libraryVisible: true };
  }
}

/** Lưu trạng thái ẩn/hiện cho từng sidebar một cách độc lập, bỏ qua lỗi storage. */
export function saveSidebarVisibility(
  which: SidebarTarget,
  visible: boolean,
  storage?: StorageLike | null
): void {
  const target = storage === undefined ? getDefaultStorage() : storage;
  if (!target?.setItem) {
    return;
  }
  const key = which === "sidebar" ? SIDEBAR_RAIL_VISIBLE_KEY : LIBRARY_COLUMN_VISIBLE_KEY;
  try {
    target.setItem(key, visible ? "true" : "false");
  } catch {
    // Bỏ qua lỗi private mode hoặc quota
  }
}
