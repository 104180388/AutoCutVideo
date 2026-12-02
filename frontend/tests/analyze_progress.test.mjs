import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import {
  buildAnalyzeProgressSteps,
  computeWeightedClipProgress,
  createAnalysisId,
  getStageSoftCeiling,
  stepSmoothAnalyzePercent,
} from "../src/lib/analyzeProgress.ts";
import { analyzeVideoBackend, fetchAnalyzeProgress } from "../src/lib/api.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");

describe("Real AI analysis progress tracking with 1%-by-1% smooth progression", () => {
  it("createAnalysisId generates valid unique backend-compatible IDs", () => {
    const id1 = createAnalysisId();
    const id2 = createAnalysisId();
    assert.match(id1, /^[a-zA-Z0-9_-]{8,64}$/);
    assert.match(id2, /^[a-zA-Z0-9_-]{8,64}$/);
    assert.notEqual(id1, id2);
  });

  it("buildAnalyzeProgressSteps maps all 5 real pipeline stages with live sub-step details", () => {
    const refineSteps = buildAnalyzeProgressSteps(
      "refine",
      6,
      14,
      "Đang hiệu đính & tách câu (lô 6/14)..."
    );
    assert.equal(refineSteps.length, 5);
    assert.deepEqual(
      refineSteps.map((s) => s.status),
      ["completed", "completed", "running", "pending", "pending"]
    );
    assert.match(refineSteps[2].description || "", /6\/14/);

    const doneSteps = buildAnalyzeProgressSteps("completed");
    assert.deepEqual(
      doneSteps.map((s) => s.status),
      ["completed", "completed", "completed", "completed", "completed"]
    );

    const failedSteps = buildAnalyzeProgressSteps("failed", undefined, undefined, "Hết quota AI", "segment");
    assert.deepEqual(
      failedSteps.map((s) => s.status),
      ["completed", "completed", "completed", "error", "pending"]
    );
  });

  it("computeWeightedClipProgress distributes multi-clip progress smoothly across 0..100%", () => {
    assert.equal(computeWeightedClipProgress([600], 0, 54.5), 54.5);
    assert.equal(computeWeightedClipProgress([300, 600], 0, 50), 16.7);
    assert.equal(computeWeightedClipProgress([300, 600], 1, 50), 66.7);
    assert.equal(computeWeightedClipProgress([300, 600], 1, 120), 100);
    assert.equal(computeWeightedClipProgress([], 0, -5), 0);
  });

  it("stepSmoothAnalyzePercent advances strictly +1% per tick without jumping and respects stage soft ceilings", () => {
    // 1. Catch-up when backend jumps from 3% -> 70% (cache hit): MUST advance strictly +1% per tick
    let displayed = 3;
    let creepTicks = 0;
    const seen = [displayed];
    for (let i = 0; i < 10; i++) {
      const next = stepSmoothAnalyzePercent({
        displayed,
        target: 70,
        softCeiling: 71,
        ticksSinceLastCreep: creepTicks,
      });
      assert.equal(next.nextDisplayed, displayed + 1, "Must advance strictly +1% per tick");
      displayed = next.nextDisplayed;
      creepTicks = next.nextTicksSinceLastCreep;
      seen.push(displayed);
    }
    assert.deepEqual(seen, [3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13]);

    // 2. Gentle creep inside an active stage never crosses into the next stage ceiling
    const transcribeCeiling = getStageSoftCeiling("transcribe", 20);
    assert.equal(transcribeCeiling, 41);
    let d2 = 40;
    let c2 = 0;
    for (let i = 0; i < 60; i++) {
      const res = stepSmoothAnalyzePercent({
        displayed: d2,
        target: 20,
        softCeiling: transcribeCeiling,
        ticksSinceLastCreep: c2,
        creepEveryTicks: 5,
      });
      assert.ok(res.nextDisplayed - d2 <= 1, "Never jump more than 1% per tick");
      assert.ok(res.nextDisplayed <= 41, "Never cross transcribe soft ceiling 41%");
      d2 = res.nextDisplayed;
      c2 = res.nextTicksSinceLastCreep;
    }
    assert.equal(d2, 41);

    // 3. Batch-aware ceiling inside refine stays close to current batch progress
    const batchCeiling = getStageSoftCeiling("refine", 49, 3, 14);
    assert.ok(batchCeiling >= 50 && batchCeiling <= 53, `Expected tight batch ceiling near 51%, got ${batchCeiling}`);

    // 4. Failed stage freezes progress immediately
    assert.equal(getStageSoftCeiling("failed", 55), 55);
  });

  it("api.ts forwards analysisId in POST /analyze and fetches live snapshots via GET /analyze/progress/{id}", async () => {
    const originalFetch = globalThis.fetch;
    const calls = [];
    globalThis.fetch = async (url, init) => {
      calls.push({ url: String(url), init });
      if (String(url).includes("/analyze/progress/")) {
        return new Response(
          JSON.stringify({
            analysisId: "ana_unit_test_01",
            status: "running",
            percent: 62.5,
            stage: "refine",
            current: 7,
            total: 12,
            message: "Đang hiệu đính lô 7/12...",
          }),
          { status: 200, headers: { "Content-Type": "application/json" } }
        );
      }
      return new Response(JSON.stringify({ status: "SUCCESS", mode: "analyzed" }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    };

    try {
      await analyzeVideoBackend({
        videoName: "lecture.mp4",
        lesson: "Bài 1",
        duration: 600,
        analysisId: "ana_unit_test_01",
      });
      const postBody = JSON.parse(String(calls[0].init?.body || "{}"));
      assert.equal(postBody.analysisId, "ana_unit_test_01");

      const snap = await fetchAnalyzeProgress("ana_unit_test_01");
      assert.ok(snap, "Expected valid progress snapshot");
      assert.equal(snap.percent, 62.5);
      assert.equal(snap.stage, "refine");
      assert.equal(snap.current, 7);
      assert.equal(snap.total, 12);
    } finally {
      globalThis.fetch = originalFetch;
    }
  });

  it("page.tsx removes fake 85%/96% timers and wires real polling + 1%-by-1% smooth stepper with ExportProgressModal", () => {
    const pageSrc = fs.readFileSync(path.join(FRONTEND_ROOT, "src/app/page.tsx"), "utf-8");
    const modalSrc = fs.readFileSync(
      path.join(FRONTEND_ROOT, "src/components/ExportProgressModal.tsx"),
      "utf-8"
    );

    assert.doesNotMatch(
      pageSrc,
      /Math\.min\(\s*85\s*,/,
      "page.tsx must not cap analyze progress with a fake 85% ceiling"
    );
    assert.doesNotMatch(
      pageSrc,
      /Math\.min\(\s*96\s*,/,
      "page.tsx must not run a second fake 96% header progress timer"
    );
    assert.match(pageSrc, /fetchAnalyzeProgress/);
    assert.match(pageSrc, /createAnalysisId/);
    assert.match(pageSrc, /buildAnalyzeProgressSteps/);
    assert.match(pageSrc, /computeWeightedClipProgress/);
    assert.match(pageSrc, /stepSmoothAnalyzePercent/);
    assert.match(pageSrc, /getStageSoftCeiling/);
    assert.doesNotMatch(
      pageSrc,
      /while\s*\(\s*displayedPercent\s*<\s*100\s*\)/,
      "Progress animation must NEVER block or delay AI completion with artificial sleep loops"
    );

    assert.match(modalSrc, /Đã chạy/);
    assert.match(modalSrc, /mode === "render"/);
  });
});
