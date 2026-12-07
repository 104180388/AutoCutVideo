import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import {
  DEFAULT_SEC_PER_VIDEO_SEC,
  F10_STAGE_RANGES,
  MAX_RUNNING_PERCENT,
  computeAnalysisProgressSnapshot,
  computeClipProgressRanges,
  computeHybridTargetPercent,
  createCompletedAnalysisSteps,
  estimateClipAnalysisSeconds,
  formatDisplayPercent,
  formatElapsedClock,
  loadAnalysisSpeedRate,
  markActiveStepError,
  recordAnalysisSpeedSample,
  stepDisplayPercent,
} from "../src/lib/analysisProgress.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");

function createMemoryStorage(initial = {}) {
  const store = new Map(Object.entries(initial));
  return {
    getItem(key) {
      return store.has(key) ? store.get(key) : null;
    },
    setItem(key, value) {
      store.set(key, String(value));
    },
  };
}

test("estimateClipAnalysisSeconds scales with video duration and keeps short videos smooth", () => {
  const tiny = estimateClipAnalysisSeconds(0);
  const negative = estimateClipAnalysisSeconds(-30);
  const nanVal = estimateClipAnalysisSeconds(Number.NaN);
  const oneMin = estimateClipAnalysisSeconds(60);
  const tenMin = estimateClipAnalysisSeconds(600);
  const huge = estimateClipAnalysisSeconds(36_000);

  assert.ok(tiny >= 14, `Video rất ngắn phải có ước lượng tối thiểu >= 14s để không giật đầu, nhận ${tiny}`);
  assert.equal(negative, tiny);
  assert.equal(nanVal, tiny);
  assert.ok(oneMin >= 16, `Video 1 phút cần ước lượng thực tế >= 16s, nhận ${oneMin}`);
  assert.ok(tenMin > oneMin, `Video 10 phút (${tenMin}s) phải ước lượng lâu hơn video 1 phút (${oneMin}s)`);
  assert.ok(huge <= 480, `Video quá dài phải được kẹp <= 480s, nhận ${huge}`);
});

test("computeClipProgressRanges partitions [0, MAX_RUNNING_PERCENT] proportionally without gaps", () => {
  const single = computeClipProgressRanges([300]);
  assert.equal(single.length, 1);
  assert.equal(single[0].start, 0);
  assert.equal(single[0].end, MAX_RUNNING_PERCENT);

  const multi = computeClipProgressRanges([600, 300, 300]);
  assert.equal(multi.length, 3);
  assert.equal(multi[0].start, 0);
  assert.equal(multi[0].end, multi[1].start);
  assert.equal(multi[1].end, multi[2].start);
  assert.equal(multi[2].end, MAX_RUNNING_PERCENT);

  const span0 = multi[0].end - multi[0].start;
  const span1 = multi[1].end - multi[1].start;
  assert.ok(span0 > span1, "Clip dài hơn (600s) phải chiếm dải % lớn hơn clip ngắn (300s)");

  const empty = computeClipProgressRanges([]);
  assert.equal(empty.length, 1);
  assert.equal(empty[0].start, 0);
  assert.equal(empty[0].end, MAX_RUNNING_PERCENT);
});

test("asymptotic progress does NOT jump to 75% in 5s, increases monotonically, and stays gentle on 1-min videos", () => {
  // Video 1 phút: giây đầu phải êm (< 14% ở t=1s)
  const shortAt1s = computeAnalysisProgressSnapshot({
    clipDurationsSec: [60],
    activeClipIndex: 0,
    clipElapsedSec: 1,
    totalElapsedSec: 1,
    previousPercent: 0,
  });
  assert.ok(shortAt1s.percent < 14, `Video 1 phút ở giây 1 phải đi êm (<14%), nhận ${shortAt1s.percent}%`);

  // Video 10 phút: kiểm tra quỹ đạo dài hạn
  const durations = [600];
  const times = [0, 1, 3, 5, 10, 20, 40, 60, 100, 180, 360];
  let prev = 0;
  const values = [];

  for (const t of times) {
    const snap = computeAnalysisProgressSnapshot({
      clipDurationsSec: durations,
      activeClipIndex: 0,
      clipElapsedSec: t,
      totalElapsedSec: t,
      previousPercent: prev,
    });
    assert.ok(snap.percent >= prev, `Tiến độ tại t=${t}s không được tụt lùi (${snap.percent}% < ${prev}%)`);
    assert.ok(snap.percent <= MAX_RUNNING_PERCENT, `Không được vượt trần ${MAX_RUNNING_PERCENT}% khi đang chạy`);
    prev = snap.percent;
    values.push({ t, percent: snap.percent });
  }

  const at5s = values.find((v) => v.t === 5).percent;
  const at60s = values.find((v) => v.t === 60).percent;
  const at180s = values.find((v) => v.t === 180).percent;

  assert.ok(at5s < 25, `Sau 5s với video 10 phút không được giật quá cao (nhận ${at5s}%)`);
  assert.ok(at60s > at5s + 30, `Tiến độ phải tăng rõ rệt khi chạy gần T_est (${at5s}% -> ${at60s}%)`);
  assert.ok(at180s > at60s && at180s > 90, `Chạy lâu phải tiếp tục bò mượt vào vùng >90% (nhận ${at180s}%)`);
});

test("multi-clip progress advances truthfully across clips and never drops backwards", () => {
  const durations = [300, 300];
  const clip0Mid = computeAnalysisProgressSnapshot({
    clipDurationsSec: durations,
    activeClipIndex: 0,
    clipElapsedSec: 12,
    totalElapsedSec: 12,
    previousPercent: 0,
  });
  assert.ok(clip0Mid.percent < 48);
  assert.match(clip0Mid.actionText, /\[Video 1\/2\]/);

  const clip1Start = computeAnalysisProgressSnapshot({
    clipDurationsSec: durations,
    activeClipIndex: 1,
    clipElapsedSec: 0,
    totalElapsedSec: 13,
    previousPercent: clip0Mid.percent,
  });
  assert.ok(clip1Start.percent >= 48, `Sang clip 2/2 phải nhảy thật qua mốc 48%, nhận ${clip1Start.percent}%`);
  assert.match(clip1Start.actionText, /\[Video 2\/2\]/);

  const guarded = computeAnalysisProgressSnapshot({
    clipDurationsSec: durations,
    activeClipIndex: 1,
    clipElapsedSec: 0,
    totalElapsedSec: 50,
    previousPercent: 55,
  });
  assert.ok(guarded.percent >= 55, "Không bao giờ được giảm thấp hơn previousPercent");
});

test("Hybrid sub-stage creep anchors to F10 server events and never crosses next stage before confirmation", () => {
  assert.deepEqual(F10_STAGE_RANGES.whisper, [10, 70]);
  assert.deepEqual(F10_STAGE_RANGES.refine, [70, 85]);
  assert.deepEqual(F10_STAGE_RANGES.segment, [85, 100]);

  // Server vừa báo whisper 25%, chưa có event mới trong 8s -> tự bò mượt nhưng KHÔNG vượt quá 68.5%
  const t0 = computeHybridTargetPercent({
    serverPercent: 25,
    serverStage: "whisper",
    sinceServerEventSec: 0,
    previousTarget: 20,
  });
  const t8 = computeHybridTargetPercent({
    serverPercent: 25,
    serverStage: "whisper",
    sinceServerEventSec: 8,
    previousTarget: t0,
  });
  const t600 = computeHybridTargetPercent({
    serverPercent: 25,
    serverStage: "whisper",
    sinceServerEventSec: 600,
    previousTarget: t8,
  });

  assert.equal(t0, 25);
  assert.ok(t8 > t0 && t8 < 68.5, `Sub-stage creep sau 8s phải bò nhẹ (${t0}% -> ${t8}%)`);
  assert.ok(t600 <= 68.5, `Sub-stage creep không bao giờ được vượt qua ngưỡng an toàn stageEnd - 1.5 (68.5%), nhận ${t600}%`);

  // Explicit stageEnd (ví dụ chunk Whisper 1/3 chạy 10..30%)
  const chunkCreep = computeHybridTargetPercent({
    serverPercent: 12,
    serverStage: "whisper",
    serverStageEnd: 30,
    sinceServerEventSec: 120,
    previousTarget: 12,
  });
  assert.ok(chunkCreep > 12 && chunkCreep <= 28.5, `Chunk creep phải dừng <= 28.5%, nhận ${chunkCreep}%`);

  // Cache hit nhảy vọt 12% -> 68%: target lập tức cập nhật lên 68% không thụt lùi
  const cacheJump = computeHybridTargetPercent({
    serverPercent: 68,
    serverStage: "refine",
    sinceServerEventSec: 0,
    previousTarget: chunkCreep,
  });
  assert.equal(cacheJump, 68);

  // Server gửi mốc nhỏ hơn previousTarget (nhiễu chồng lấn): giữ nguyên đơn điệu
  const noisy = computeHybridTargetPercent({
    serverPercent: 65,
    serverStage: "whisper",
    sinceServerEventSec: 0,
    previousTarget: 68,
  });
  assert.equal(noisy, 68);

  // Khi hoàn tất -> 100
  const done = computeHybridTargetPercent({
    serverPercent: 95,
    serverStage: "segment",
    sinceServerEventSec: 0,
    previousTarget: 95,
    isDone: true,
  });
  assert.equal(done, 100);
});

test("stepDisplayPercent provides 60fps exponential damping, clamps tab-sleep dt, and finishes crisply to 100", () => {
  // Mô phỏng nhảy cache 12% -> 68% ở 60fps: không nhảy bụp 1 frame, lướt êm trong ~0.5-1.2s
  let display = 12;
  const firstFrame = stepDisplayPercent(display, 68, 1 / 60);
  assert.ok(firstFrame > 12 && firstFrame < 18, `Frame đầu sau bước nhảy lớn phải lướt êm (12 -> ${firstFrame})`);

  for (let i = 0; i < 60; i++) {
    const next = stepDisplayPercent(display, 68, 1 / 60);
    assert.ok(next >= display, "Display không bao giờ được lùi");
    display = next;
  }
  assert.ok(display > 64 && display <= 68, `Sau 1s (60 frame) phải tiệm cận mượt tới 68%, nhận ${display}`);

  // Tab background 5 giây (dt = 5s) phải kẹp dt <= 0.1s để tránh giật khi quay lại tab
  const afterSleep = stepDisplayPercent(20, 80, 5.0);
  assert.ok(afterSleep < 40, `Khi tab thức dậy (dt=5s), kẹp dt phải ngăn nhảy vụt (20 -> ${afterSleep})`);

  // Khi kết thúc (isFinishing=true): lướt dứt khoát chạm đúng 100 trong <= 0.6s (36 frames)
  let fin = 45;
  for (let i = 0; i < 45; i++) {
    fin = stepDisplayPercent(fin, 100, 1 / 60, { isFinishing: true });
  }
  assert.equal(fin, 100, `Khi finishing phải chạm chính xác 100 trong <0.75s, nhận ${fin}`);
});

test("formatDisplayPercent never displays 100% while still running", () => {
  assert.equal(formatDisplayPercent(0, false), 0);
  assert.equal(formatDisplayPercent(42.9, false), 42);
  assert.equal(formatDisplayPercent(99.9, false), 99, "Khi chưa done, 99.9% KHÔNG được làm tròn thành 100%");
  assert.equal(formatDisplayPercent(100, false), 99, "Khi chưa done, tối đa hiển thị 99%");
  assert.equal(formatDisplayPercent(99.6, true), 100, "Khi đã done và >=99.5% phải hiện 100%");
  assert.equal(formatDisplayPercent(100, true), 100);
});

test("loadAnalysisSpeedRate, recordAnalysisSpeedSample, formatElapsedClock, and step helpers work safely", () => {
  assert.equal(loadAnalysisSpeedRate(null), DEFAULT_SEC_PER_VIDEO_SEC);

  const brokenStorage = {
    getItem() {
      throw new Error("SecurityError");
    },
    setItem() {
      throw new Error("QuotaExceededError");
    },
  };
  assert.equal(loadAnalysisSpeedRate(brokenStorage), DEFAULT_SEC_PER_VIDEO_SEC);
  assert.equal(recordAnalysisSpeedSample(300, 40, brokenStorage), DEFAULT_SEC_PER_VIDEO_SEC);

  const mem = createMemoryStorage();
  assert.equal(recordAnalysisSpeedSample(600, 1.5, mem), DEFAULT_SEC_PER_VIDEO_SEC);

  const updated = recordAnalysisSpeedSample(300, 72, mem);
  assert.ok(updated > DEFAULT_SEC_PER_VIDEO_SEC);
  assert.equal(loadAnalysisSpeedRate(mem), updated);

  assert.equal(formatElapsedClock(0), "00:00");
  assert.equal(formatElapsedClock(-5), "00:00");
  assert.equal(formatElapsedClock(90.7), "01:30");

  const completed = createCompletedAnalysisSteps();
  assert.equal(completed.length, 4);
  assert.ok(completed.every((s) => s.status === "completed"));

  const errored = markActiveStepError([
    { id: "step-probe", title: "1", status: "completed" },
    { id: "step-whisper", title: "2", status: "running" },
    { id: "step-segment", title: "3", status: "pending" },
  ]);
  assert.equal(errored[1].status, "error");
});

test("UI components, globals.css, hook, and page.tsx wire 60fps GPU smooth progress cleanly", () => {
  const cssSrc = fs.readFileSync(path.join(FRONTEND_ROOT, "src/app/globals.css"), "utf-8");
  assert.match(cssSrc, /@keyframes\s+autocut-progress-shimmer/);
  assert.match(cssSrc, /\.autocut-progress-shimmer/);
  assert.match(cssSrc, /prefers-reduced-motion/);

  const hookSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/lib/useSmoothAnalysisProgress.ts"),
    "utf-8"
  );
  assert.match(hookSrc, /requestAnimationFrame/);
  assert.match(hookSrc, /cancelAnimationFrame/);
  assert.match(hookSrc, /stepDisplayPercent/);
  assert.match(hookSrc, /computeHybridTargetPercent/);
  assert.match(hookSrc, /reportServerProgress/);

  const pageSrc = fs.readFileSync(path.join(FRONTEND_ROOT, "src/app/page.tsx"), "utf-8");
  assert.match(pageSrc, /@\/lib\/useSmoothAnalysisProgress/);
  assert.ok(!pageSrc.includes("analyzeTickerRef"), "page.tsx phải xoá timer random analyzeTickerRef");
  assert.match(pageSrc, /await\s+finishAnalysisProgress\(/);

  const modalSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/ExportProgressModal.tsx"),
    "utf-8"
  );
  assert.match(modalSrc, /translateX\(/, "Modal phải dùng GPU transform translateX thay vì reflow width");
  assert.match(modalSrc, /autocut-progress-shimmer/);
  assert.match(modalSrc, /tabular-nums/);
  assert.match(modalSrc, /formatDisplayPercent/);
  assert.match(modalSrc, /AI đang bóc băng/);

  for (const rel of [
    "src/components/StudioHeader.tsx",
    "src/components/TranscriptScenesPanel.tsx",
    "src/components/VideoCanvasViewport.tsx",
  ]) {
    const src = fs.readFileSync(path.join(FRONTEND_ROOT, rel), "utf-8");
    assert.match(src, /translateX\(/, `${rel} phải dùng GPU transform translateX`);
    assert.match(src, /tabular-nums/, `${rel} phải dùng tabular-nums chống rung số`);
    assert.match(src, /formatDisplayPercent/, `${rel} phải dùng formatDisplayPercent (Math.floor)`);
  }
});
