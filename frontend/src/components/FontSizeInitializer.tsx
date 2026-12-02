"use client";

import { useEffect } from "react";
import {
  applyWebFontSize,
  FONT_SIZE_STORAGE_KEY,
  loadSavedFontSize,
} from "@/lib/fontSize";

/** Synchronizes the user's persisted font-size preference across every route. */
export default function FontSizeInitializer() {
  useEffect(() => {
    applyWebFontSize(loadSavedFontSize());

    const handleStorage = (event: StorageEvent) => {
      if (event.key === FONT_SIZE_STORAGE_KEY) {
        applyWebFontSize(loadSavedFontSize());
      }
    };

    window.addEventListener("storage", handleStorage);
    return () => window.removeEventListener("storage", handleStorage);
  }, []);

  return null;
}
