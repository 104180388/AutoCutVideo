export const DEFAULT_FONT_SIZE = 14;
export const MIN_FONT_SIZE = 12;
export const MAX_FONT_SIZE = 20;
export const FONT_SIZE_PRESETS = [12, 13, 14, 15, 16, 18, 20] as const;
export const FONT_SIZE_STORAGE_KEY = "autocut_web_font_size";

interface StorageReader {
  getItem: (key: string) => string | null;
}

interface StorageWriter {
  setItem: (key: string, value: string) => void;
}

interface DocumentStyleTarget {
  documentElement: {
    style: {
      setProperty: (name: string, value: string) => void;
    };
  };
}

/** Clamp any input value into the supported web font-size range [12..20]px. */
export function clampFontSize(size: unknown): number {
  const parsed =
    typeof size === "number"
      ? size
      : typeof size === "string" && size.trim().length > 0
        ? Number(size)
        : Number.NaN;

  if (!Number.isFinite(parsed)) {
    return DEFAULT_FONT_SIZE;
  }

  return Math.min(MAX_FONT_SIZE, Math.max(MIN_FONT_SIZE, Math.round(parsed)));
}

/** Load saved web font size from storage, falling back to DEFAULT_FONT_SIZE (14px). */
export function loadSavedFontSize(storage?: StorageReader | null): number {
  const target =
    storage !== undefined
      ? storage
      : typeof window !== "undefined"
        ? window.localStorage
        : null;
  if (!target) {
    return DEFAULT_FONT_SIZE;
  }

  try {
    const raw = target.getItem(FONT_SIZE_STORAGE_KEY);
    if (raw === null) {
      return DEFAULT_FONT_SIZE;
    }
    return clampFontSize(raw);
  } catch {
    return DEFAULT_FONT_SIZE;
  }
}

/** Persist clamped web font size in storage and return the normalized value. */
export function saveFontSize(size: number, storage?: StorageWriter | null): number {
  const normalized = clampFontSize(size);
  const target =
    storage !== undefined
      ? storage
      : typeof window !== "undefined"
        ? window.localStorage
        : null;

  if (target) {
    try {
      target.setItem(FONT_SIZE_STORAGE_KEY, String(normalized));
    } catch {
      // Ignore storage quota or private-mode errors
    }
  }

  return normalized;
}

/** Apply web font size across all pages via root CSS variables. */
export function applyWebFontSize(
  size: number,
  doc?: DocumentStyleTarget | null,
): number {
  const normalized = clampFontSize(size);
  const scale = Number((normalized / DEFAULT_FONT_SIZE).toFixed(4));
  const target =
    doc !== undefined
      ? doc
      : typeof document !== "undefined"
        ? document
        : null;

  if (target) {
    target.documentElement.style.setProperty("--app-font-size", `${normalized}px`);
    target.documentElement.style.setProperty("--app-font-scale", String(scale));
  }

  return normalized;
}
