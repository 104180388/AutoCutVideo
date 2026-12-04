"use client";

import React, { useEffect, useRef, useState } from "react";
import { Minus, Plus, RotateCcw, Type } from "lucide-react";
import {
  applyWebFontSize,
  clampFontSize,
  DEFAULT_FONT_SIZE,
  FONT_SIZE_PRESETS,
  FONT_SIZE_STORAGE_KEY,
  loadSavedFontSize,
  MAX_FONT_SIZE,
  MIN_FONT_SIZE,
  saveFontSize,
} from "@/lib/fontSize";

/** Compact font-size adjuster placed right next to the Export button in the top bar. */
export function FontSizePicker() {
  const [fontSize, setFontSize] = useState<number>(DEFAULT_FONT_SIZE);
  const [isOpen, setIsOpen] = useState(false);
  const containerRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const saved = loadSavedFontSize();
    setFontSize(saved);
    applyWebFontSize(saved);

    const handleStorage = (event: StorageEvent) => {
      if (event.key === FONT_SIZE_STORAGE_KEY) {
        const synced = loadSavedFontSize();
        setFontSize(synced);
        applyWebFontSize(synced);
      }
    };

    window.addEventListener("storage", handleStorage);
    return () => window.removeEventListener("storage", handleStorage);
  }, []);

  useEffect(() => {
    if (!isOpen) return;

    const handlePointerDown = (event: MouseEvent) => {
      if (
        containerRef.current &&
        !containerRef.current.contains(event.target as Node)
      ) {
        setIsOpen(false);
      }
    };

    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setIsOpen(false);
      }
    };

    document.addEventListener("mousedown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("mousedown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [isOpen]);

  const updateFontSize = (nextValue: number) => {
    const normalized = clampFontSize(nextValue);
    setFontSize(normalized);
    saveFontSize(normalized);
    applyWebFontSize(normalized);
  };

  return (
    <div ref={containerRef} className="relative">
      <div
        role="group"
        aria-label="Điều chỉnh cỡ chữ trang web"
        className="flex items-center rounded-xl bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-700 shadow-2xs overflow-hidden"
      >
        <button
          type="button"
          onClick={() => updateFontSize(fontSize - 1)}
          disabled={fontSize <= MIN_FONT_SIZE}
          title={`Giảm cỡ chữ (tối thiểu ${MIN_FONT_SIZE}px)`}
          aria-label="Giảm cỡ chữ"
          className="px-2 py-1.5 text-slate-600 dark:text-slate-300 hover:bg-slate-100 dark:hover:bg-slate-800 disabled:opacity-40 disabled:pointer-events-none transition cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-indigo-500"
        >
          <Minus className="w-3.5 h-3.5" />
        </button>

        <button
          type="button"
          onClick={() => setIsOpen((prev) => !prev)}
          aria-expanded={isOpen}
          aria-haspopup="dialog"
          aria-label={`Cỡ chữ hiện tại ${fontSize}px, nhấn để mở tùy chọn`}
          title="Chỉnh cỡ chữ toàn trang web (mặc định 14px)"
          style={{ fontSize: "13px", lineHeight: "1.2" }}
          className="px-2 py-1.5 min-w-[56px] flex items-center justify-center gap-1 font-semibold text-slate-700 dark:text-slate-200 hover:bg-slate-50 dark:hover:bg-slate-800 border-x border-slate-200/80 dark:border-slate-700 transition cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-indigo-500"
        >
          <Type className="w-3.5 h-3.5 text-indigo-600 dark:text-indigo-400 shrink-0" />
          <span className="tabular-nums">{fontSize}px</span>
        </button>

        <button
          type="button"
          onClick={() => updateFontSize(fontSize + 1)}
          disabled={fontSize >= MAX_FONT_SIZE}
          title={`Tăng cỡ chữ (tối đa ${MAX_FONT_SIZE}px)`}
          aria-label="Tăng cỡ chữ"
          className="px-2 py-1.5 text-slate-600 dark:text-slate-300 hover:bg-slate-100 dark:hover:bg-slate-800 disabled:opacity-40 disabled:pointer-events-none transition cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-indigo-500"
        >
          <Plus className="w-3.5 h-3.5" />
        </button>
      </div>

      {isOpen && (
        <div
          role="dialog"
          aria-label="Chọn cỡ chữ trang web"
          className="absolute right-0 top-full mt-2 w-64 rounded-2xl bg-white dark:bg-slate-900 border border-slate-200 dark:border-slate-700 shadow-xl p-3.5 z-50"
        >
          <div className="flex items-center justify-between gap-2 pb-2.5 border-b border-slate-100 dark:border-slate-800">
            <div>
              <p className="font-semibold text-slate-800 dark:text-slate-100">
                Cỡ chữ hiển thị
              </p>
              <p className="text-slate-500 dark:text-slate-400">
                Mặc định {DEFAULT_FONT_SIZE}px · đồng bộ mọi trang
              </p>
            </div>
            <button
              type="button"
              onClick={() => updateFontSize(DEFAULT_FONT_SIZE)}
              disabled={fontSize === DEFAULT_FONT_SIZE}
              title="Khôi phục cỡ chữ mặc định 14px"
              className="inline-flex items-center gap-1 px-2 py-1 rounded-lg font-medium text-indigo-600 dark:text-indigo-400 hover:bg-indigo-50 dark:hover:bg-indigo-950/60 disabled:opacity-40 disabled:pointer-events-none transition cursor-pointer"
            >
              <RotateCcw className="w-3.5 h-3.5" />
              <span>{DEFAULT_FONT_SIZE}px</span>
            </button>
          </div>

          <div className="pt-3 space-y-3">
            <div className="grid grid-cols-4 gap-1.5">
              {FONT_SIZE_PRESETS.map((preset) => {
                const isSelected = preset === fontSize;
                return (
                  <button
                    key={preset}
                    type="button"
                    onClick={() => updateFontSize(preset)}
                    className={`px-2 py-1.5 rounded-lg font-semibold tabular-nums border transition cursor-pointer ${
                      isSelected
                        ? "bg-indigo-600 text-white border-indigo-600 shadow-2xs"
                        : "bg-slate-50 dark:bg-slate-800 text-slate-700 dark:text-slate-200 border-slate-200 dark:border-slate-700 hover:border-indigo-400"
                    }`}
                  >
                    {preset}px
                  </button>
                );
              })}
            </div>

            <div className="flex items-center gap-2.5">
              <span className="text-slate-500 dark:text-slate-400 tabular-nums shrink-0">
                {MIN_FONT_SIZE}px
              </span>
              <input
                type="range"
                min={MIN_FONT_SIZE}
                max={MAX_FONT_SIZE}
                step={1}
                value={fontSize}
                onChange={(e) => updateFontSize(Number(e.target.value))}
                aria-label="Thanh trượt cỡ chữ"
                className="w-full accent-indigo-600 cursor-pointer"
              />
              <span className="text-slate-500 dark:text-slate-400 tabular-nums shrink-0">
                {MAX_FONT_SIZE}px
              </span>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
