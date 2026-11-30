import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import {
  AUDIO_TRACK_VISIBILITY_KEY,
  buildWaveformBars,
  computeWaveformBarState,
  loadAudioTrackVisible,
  saveAudioTrackVisible,
} from "../src/lib/audioWaveform.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");

test("buildWaveformBars phản ánh mật độ lời thoại từ transcript và giữ biên hợp lệ", () => {
  const transcript = {
    video: "demo.mp4",
    duration: 100,
    language: "vi",
    sentences: [
      { id: "S1", start: 5, end: 25, text: "Đây là đoạn đang nói rõ ràng và liên tục.", words: [] },
    ],
  };

  const barsWithTranscript = buildWaveformBars({ count: 100, duration: 100, transcript });
  assert.equal(barsWithTranscript.length, 100);
  for (const h of barsWithTranscript) {
    assert.ok(h >= 16 && h <= 98, `Chiều cao cột (${h}) phải nằm trong [16, 98]`);
  }

  const speechRegionAvg =
    barsWithTranscript.slice(8, 22).reduce((sum, v) => sum + v, 0) / 14;
  const silentRegionAvg =
    barsWithTranscript.slice(60, 74).reduce((sum, v) => sum + v, 0) / 14;

  assert.ok(
    speechRegionAvg > silentRegionAvg,
    `Vùng có lời thoại (${speechRegionAvg.toFixed(1)}) phải nổi bật hơn vùng lặng (${silentRegionAvg.toFixed(1)})`
  );
});

test("computeWaveformBarState xử lý tiến độ playhead, khoảng đã xóa, mute và ẩn track", () => {
  const gaps = [{ start: 30, end: 40 }];

  const activePlaying = computeWaveformBarState({
    barIndex: 20,
    barCount: 100,
    baseHeight: 80,
    currentTime: 21,
    totalDuration: 100,
    deletedGaps: gaps,
    isPlaying: true,
    isMuted: false,
    volume: 100,
    isVisible: true,
  });

  assert.equal(activePlaying.isInDeletedGap, false);
  assert.equal(activePlaying.isPlayed, true);
  assert.equal(activePlaying.isNearPlayhead, true);
  assert.equal(activePlaying.isAnimating, true);
  assert.ok(activePlaying.scale > 0.75);

  const deletedBar = computeWaveformBarState({
    barIndex: 35,
    barCount: 100,
    baseHeight: 80,
    currentTime: 21,
    totalDuration: 100,
    deletedGaps: gaps,
    isPlaying: true,
    isMuted: false,
    volume: 100,
    isVisible: true,
  });
  assert.equal(deletedBar.isInDeletedGap, true);
  assert.equal(deletedBar.isAnimating, false);
  assert.ok(deletedBar.scale <= 0.25);

  const mutedBar = computeWaveformBarState({
    barIndex: 20,
    barCount: 100,
    baseHeight: 80,
    currentTime: 21,
    totalDuration: 100,
    deletedGaps: [],
    isPlaying: true,
    isMuted: true,
    volume: 100,
    isVisible: true,
  });
  assert.equal(mutedBar.isAnimating, false);
  assert.ok(mutedBar.scale <= 0.25);

  const hiddenBar = computeWaveformBarState({
    barIndex: 20,
    barCount: 100,
    baseHeight: 80,
    currentTime: 21,
    totalDuration: 100,
    deletedGaps: [],
    isPlaying: true,
    isMuted: false,
    volume: 100,
    isVisible: false,
  });
  assert.equal(hiddenBar.isAnimating, false);
});

test("loadAudioTrackVisible và saveAudioTrackVisible lưu trạng thái ẩn/hiện an toàn", () => {
  const store = new Map();
  const mockStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
  };

  assert.equal(loadAudioTrackVisible(mockStorage), true);
  saveAudioTrackVisible(false, mockStorage);
  assert.equal(store.get(AUDIO_TRACK_VISIBILITY_KEY), "false");
  assert.equal(loadAudioTrackVisible(mockStorage), false);
  saveAudioTrackVisible(true, mockStorage);
  assert.equal(loadAudioTrackVisible(mockStorage), true);

  assert.equal(
    loadAudioTrackVisible({
      getItem: () => {
        throw new Error("storage blocked");
      },
    }),
    true
  );
});

test("StudioTimeline.tsx và globals.css cài đặt sóng âm động, prefers-reduced-motion và nút ẩn/hiện âm thanh", () => {
  const timelineSource = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/StudioTimeline.tsx"),
    "utf-8"
  );
  const cssSource = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/app/globals.css"),
    "utf-8"
  );

  assert.ok(
    timelineSource.includes("audioWaveform"),
    "StudioTimeline phải sử dụng helper từ audioWaveform.ts"
  );
  assert.ok(
    timelineSource.includes("isAudioTrackVisible") || timelineSource.includes("showAudioTrack"),
    "StudioTimeline phải quản lý trạng thái ẩn/hiện track Âm thanh"
  );
  assert.ok(
    timelineSource.includes("aria-expanded") && timelineSource.includes("Âm thanh"),
    "Phải có nút bật/tắt hiển thị Âm thanh accessible trên toolbar"
  );
  assert.ok(
    timelineSource.includes("autocut-wave-bar"),
    "Các cột sóng âm phải gắn class animation autocut-wave-bar"
  );
  assert.ok(
    cssSource.includes("@keyframes autocut-wave-pulse"),
    "globals.css phải định nghĩa @keyframes autocut-wave-pulse dùng transform"
  );
  assert.ok(
    cssSource.includes("prefers-reduced-motion"),
    "globals.css phải có nhánh @media (prefers-reduced-motion: reduce)"
  );
});
