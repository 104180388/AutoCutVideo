import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import {
  MAX_MERGE_SELECTION,
  getSelectableSegmentIds,
  toggleAdjacentPairSegmentId,
} from "../src/lib/mergeSelection.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");

const sampleSegments = [
  { id: "seg_1", section_no: 1, section: "01", topic_no: 1, topic: "Mở đầu", slug: "mo-dau", start_id: "S1", end_id: "S2", start: 0, end: 20, parts: [] },
  { id: "seg_2", section_no: 1, section: "01", topic_no: 2, topic: "Khái niệm", slug: "khai-niem", start_id: "S3", end_id: "S4", start: 20, end: 50, parts: [] },
  { id: "seg_3", section_no: 1, section: "01", topic_no: 3, topic: "Ví dụ", slug: "vi-du", start_id: "S5", end_id: "S6", start: 50, end: 90, parts: [] },
  { id: "seg_4", section_no: 1, section: "01", topic_no: 4, topic: "Tổng kết", slug: "tong-ket", start_id: "S7", end_id: "S8", start: 90, end: 120, parts: [] },
];

test("getSelectableSegmentIds restricts choices to immediate mergeable neighbors and caps at 2 segments", () => {
  assert.equal(MAX_MERGE_SELECTION, 2);

  // Chưa chọn gì: cho phép chọn bất kỳ phân đoạn nào
  const allSelectable = getSelectableSegmentIds(sampleSegments, []);
  assert.deepEqual([...allSelectable], ["seg_1", "seg_2", "seg_3", "seg_4"]);

  // Chọn seg_2 -> chỉ seg_1, seg_2, seg_3 khả dụng; seg_4 bị khóa
  const fromMiddle = getSelectableSegmentIds(sampleSegments, ["seg_2"]);
  assert.deepEqual([...fromMiddle].sort(), ["seg_1", "seg_2", "seg_3"]);
  assert.equal(fromMiddle.has("seg_4"), false);

  // Chọn seg_1 -> chỉ seg_1, seg_2 khả dụng
  const fromEdge = getSelectableSegmentIds(sampleSegments, ["seg_1"]);
  assert.deepEqual([...fromEdge].sort(), ["seg_1", "seg_2"]);

  // Đã chọn đủ 2 phân đoạn liền kề (seg_2, seg_3) -> không cho chọn thêm đoạn thứ 3
  const whenPairChosen = getSelectableSegmentIds(sampleSegments, ["seg_2", "seg_3"]);
  assert.deepEqual([...whenPairChosen].sort(), ["seg_2", "seg_3"]);
});

test("getSelectableSegmentIds excludes non-mergeable neighbors across deleted gaps or different videos", () => {
  const withDeletedGap = [sampleSegments[0], sampleSegments[2], sampleSegments[3]];
  // Giữa seg_1 (end=20) và seg_3 (start=50) có khoảng trống đã xóa > 0.4s -> không ghép được
  const selectableWithGap = getSelectableSegmentIds(withDeletedGap, ["seg_3"]);
  assert.equal(selectableWithGap.has("seg_1"), false);
  assert.equal(selectableWithGap.has("seg_3"), true);
  assert.equal(selectableWithGap.has("seg_4"), true);

  const joinedVideos = [
    { id: "v1", title: "V1", fileName: "v1.mp4", url: "/videos/v1.mp4", duration: 50, startOffset: 0, endOffset: 50 },
    { id: "v2", title: "V2", fileName: "v2.mp4", url: "/videos/v2.mp4", duration: 70, startOffset: 50, endOffset: 120 },
  ];
  const crossVideoSelectable = getSelectableSegmentIds(sampleSegments, ["seg_2"], joinedVideos);
  assert.equal(crossVideoSelectable.has("seg_1"), true);
  assert.equal(crossVideoSelectable.has("seg_3"), false, "Đoạn thuộc video khác không được phép chọn để gộp");
});

test("toggleAdjacentPairSegmentId blocks non-adjacent or >2 picks while allowing uncheck", () => {
  let selected = toggleAdjacentPairSegmentId(sampleSegments, [], "seg_2");
  assert.deepEqual(selected, ["seg_2"]);

  // Cố tình bấm seg_4 (không kề seg_2) -> bị chặn, giữ nguyên ["seg_2"]
  selected = toggleAdjacentPairSegmentId(sampleSegments, selected, "seg_4");
  assert.deepEqual(selected, ["seg_2"]);

  // Bấm seg_3 (liền kề seg_2) -> cho phép chọn thành cặp 2 đoạn
  selected = toggleAdjacentPairSegmentId(sampleSegments, selected, "seg_3");
  assert.deepEqual(selected, ["seg_2", "seg_3"]);

  // Cố tình bấm thêm seg_1 (thứ 3) -> bị chặn, giữ nguyên 2 đoạn
  selected = toggleAdjacentPairSegmentId(sampleSegments, selected, "seg_1");
  assert.deepEqual(selected, ["seg_2", "seg_3"]);

  // Bỏ chọn seg_2 -> còn lại seg_3 (giờ seg_2 và seg_4 lại thành kề hợp lệ)
  selected = toggleAdjacentPairSegmentId(sampleSegments, selected, "seg_2");
  assert.deepEqual(selected, ["seg_3"]);
  assert.equal(getSelectableSegmentIds(sampleSegments, selected).has("seg_4"), true);
});

test("StudioTimeline.tsx wires adjacent-pair filtering and disables/dims non-adjacent segments", () => {
  const timelineSrc = fs.readFileSync(
    path.join(FRONTEND_ROOT, "src/components/StudioTimeline.tsx"),
    "utf-8"
  );
  assert.match(timelineSrc, /getSelectableSegmentIds/);
  assert.match(timelineSrc, /toggleAdjacentPairSegmentId/);
  assert.match(timelineSrc, /disabled=\{!isSelectable\}/);
  assert.match(timelineSrc, /brightness-75/);
  assert.match(timelineSrc, /pointer-events-none/);
});
