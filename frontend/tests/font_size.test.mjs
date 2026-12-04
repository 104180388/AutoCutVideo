import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  DEFAULT_FONT_SIZE,
  MIN_FONT_SIZE,
  MAX_FONT_SIZE,
  FONT_SIZE_PRESETS,
  FONT_SIZE_STORAGE_KEY,
  clampFontSize,
  loadSavedFontSize,
  saveFontSize,
  applyWebFontSize,
} from "../src/lib/fontSize.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const frontendRoot = path.resolve(__dirname, "..");

test("fontSize constants and clamping enforce 14px default and safe bounds", () => {
  assert.equal(DEFAULT_FONT_SIZE, 14);
  assert.equal(MIN_FONT_SIZE, 12);
  assert.equal(MAX_FONT_SIZE, 20);
  assert.ok(FONT_SIZE_PRESETS.includes(14));
  assert.equal(FONT_SIZE_STORAGE_KEY, "autocut_web_font_size");

  assert.equal(clampFontSize(undefined), 14);
  assert.equal(clampFontSize(null), 14);
  assert.equal(clampFontSize(""), 14);
  assert.equal(clampFontSize("abc"), 14);
  assert.equal(clampFontSize(Number.NaN), 14);
  assert.equal(clampFontSize(8), MIN_FONT_SIZE);
  assert.equal(clampFontSize(99), MAX_FONT_SIZE);
  assert.equal(clampFontSize("16.4"), 16);
  assert.equal(clampFontSize(14), 14);
});

test("saveFontSize and loadSavedFontSize persist cleanly across storage instances", () => {
  const store = new Map();
  const mockStorage = {
    getItem: (key) => (store.has(key) ? store.get(key) : null),
    setItem: (key, val) => {
      store.set(key, val);
    },
  };

  assert.equal(loadSavedFontSize(mockStorage), 14);

  const saved = saveFontSize(16, mockStorage);
  assert.equal(saved, 16);
  assert.equal(store.get(FONT_SIZE_STORAGE_KEY), "16");
  assert.equal(loadSavedFontSize(mockStorage), 16);

  // Corrupted or out-of-range storage falls back/clamps cleanly
  store.set(FONT_SIZE_STORAGE_KEY, "not-a-number");
  assert.equal(loadSavedFontSize(mockStorage), 14);
  store.set(FONT_SIZE_STORAGE_KEY, "40");
  assert.equal(loadSavedFontSize(mockStorage), MAX_FONT_SIZE);
});

test("applyWebFontSize updates --app-font-size and --app-font-scale CSS variables", () => {
  const props = new Map();
  const mockDoc = {
    documentElement: {
      style: {
        setProperty: (name, value) => {
          props.set(name, value);
        },
      },
    },
  };

  const appliedDefault = applyWebFontSize(14, mockDoc);
  assert.equal(appliedDefault, 14);
  assert.equal(props.get("--app-font-size"), "14px");
  assert.equal(props.get("--app-font-scale"), "1");

  const appliedLarger = applyWebFontSize(21, mockDoc);
  assert.equal(appliedLarger, 20);
  assert.equal(props.get("--app-font-size"), "20px");
  assert.equal(Number(props.get("--app-font-scale")), Number((20 / 14).toFixed(4)));
});

test("globals.css unifies default 14px body/UI scale via --app-font-scale without inflating micro-badges or breaking ratios at 20px", () => {
  const globalsCss = fs.readFileSync(
    path.join(frontendRoot, "src/app/globals.css"),
    "utf8",
  );
  // Single source of truth via --app-font-scale so body/UI/headings all scale together
  assert.match(globalsCss, /--app-font-scale:\s*1/);
  assert.match(globalsCss, /--app-font-size:\s*calc\(14px \* var\(--app-font-scale,\s*1\)\)/);
  assert.match(globalsCss, /body\s*\{[\s\S]*?font-size:\s*calc\(14px \* var\(--app-font-scale,\s*1\)\)/);

  // Every text override rule must scale with --app-font-scale (never frozen at raw var(--app-font-size))
  assert.doesNotMatch(
    globalsCss,
    /\.text-xs[\s\S]*?\{[\s\S]*?font-size:\s*var\(--app-font-size/,
    "text-xs must multiply by --app-font-scale instead of static var(--app-font-size)",
  );

  // Micro graphics & compact badges (7px..11px) keep proportional compact scale instead of flattening to 14px
  assert.match(globalsCss, /\.text-\\\[7px\\\][^}]*calc\(7px \* var\(--app-font-scale,\s*1\)\)/);
  assert.match(globalsCss, /\.text-\\\[8px\\\][^}]*calc\(8px \* var\(--app-font-scale,\s*1\)\)/);
  assert.match(globalsCss, /\.text-\\\[9px\\\][^}]*calc\(9px \* var\(--app-font-scale,\s*1\)\)/);
  assert.match(globalsCss, /\.text-\\\[10px\\\][^}]*calc\(10px \* var\(--app-font-scale,\s*1\)\)/);
  assert.match(globalsCss, /\.text-\\\[11px\\\][^}]*calc\(11px \* var\(--app-font-scale,\s*1\)\)/);

  // Regular UI text (text-xs, text-sm, text-[13px], text-[14px]) uses unified 14px * scale
  assert.match(globalsCss, /\.text-xs[\s\S]*?calc\(14px \* var\(--app-font-scale,\s*1\)\)/);
  assert.match(globalsCss, /\.text-base[\s\S]*?calc\(16px \* var\(--app-font-scale,\s*1\)\)/);
});

test("tight containers allow flexible width and never clip text when scaled", () => {
  const scenesTsx = fs.readFileSync(
    path.join(frontendRoot, "src/components/TranscriptScenesPanel.tsx"),
    "utf8",
  );
  assert.doesNotMatch(scenesTsx, /max-w-\[65px\]/);
  assert.doesNotMatch(scenesTsx, /max-w-\[45px\]/);

  const timelineTsx = fs.readFileSync(
    path.join(frontendRoot, "src/components/StudioTimeline.tsx"),
    "utf8",
  );
  assert.match(timelineTsx, /min-w-36/);
});

test("root layout initializes saved font size globally and StudioHeader renders FontSizePicker beside Export", () => {
  const layoutTsx = fs.readFileSync(
    path.join(frontendRoot, "src/app/layout.tsx"),
    "utf8",
  );
  assert.match(layoutTsx, /FontSizeInitializer/);

  const headerTsx = fs.readFileSync(
    path.join(frontendRoot, "src/components/StudioHeader.tsx"),
    "utf8",
  );
  assert.match(headerTsx, /FontSizePicker/);

  // Verify FontSizePicker appears immediately beside Export inside StudioHeader
  const exportIdx = headerTsx.indexOf("onClick={onRender}");
  const exportCloseIdx = headerTsx.indexOf("</button>", exportIdx);
  const pickerIdx = headerTsx.indexOf("<FontSizePicker");
  assert.ok(exportIdx !== -1, "Export button handler should exist in StudioHeader.tsx");
  assert.ok(exportCloseIdx !== -1, "Export button closing tag should exist");
  assert.ok(pickerIdx !== -1, "<FontSizePicker should exist in StudioHeader.tsx");
  const betweenExportAndPicker = headerTsx.slice(
    exportCloseIdx + "</button>".length,
    pickerIdx,
  );
  assert.ok(
    pickerIdx > exportCloseIdx &&
      !betweenExportAndPicker.includes("<button") &&
      !betweenExportAndPicker.includes("<ThemeColorPicker"),
    "FontSizePicker should be positioned directly beside the Export button",
  );
});
