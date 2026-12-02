import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { resolveUploadedDuration } from "../src/lib/uploadDuration.ts";

const ROOT = path.resolve(import.meta.dirname, "..");

test("Ưu tiên thời lượng đo tại máy hơn mọi nguồn khác", () => {
  assert.equal(resolveUploadedDuration(276.88, 100, 60), 276.9);
});

test("Không có số đo tại máy thì dùng duration backend trả về", () => {
  assert.equal(resolveUploadedDuration(0, 276.88, 60), 276.9);
  assert.equal(resolveUploadedDuration(null, 7.04, null), 7);
});

test("Bỏ qua giá trị 0/không hợp lệ, không rơi về 60", () => {
  assert.equal(resolveUploadedDuration(0, 0, 0), 0);
  assert.equal(resolveUploadedDuration(undefined, undefined, undefined), 0);
  assert.equal(resolveUploadedDuration(NaN, Infinity, -5), 0);
});

test("Transcript chỉ là phương án cuối", () => {
  assert.equal(resolveUploadedDuration(0, 0, 123.4), 123.4);
});

test("AddVideoModal không còn gán mặc định 60 giây cho video upload", () => {
  const src = fs.readFileSync(path.join(ROOT, "src/components/AddVideoModal.tsx"), "utf-8");
  const uploadBlock = src.slice(src.indexOf("const cloudDur"));
  const end = uploadBlock.indexOf("hasRealTranscript");
  const segment = uploadBlock.slice(0, end === -1 ? 600 : end);
  assert.ok(
    !segment.includes(": 60") && !segment.includes("|| 60"),
    "Khối tính cloudDur không được dùng mặc định 60 giây"
  );
  assert.ok(segment.includes("resolveUploadedDuration"), "Phải dùng resolveUploadedDuration");
});

test("page.tsx không mặc định 60 giây khi thêm video", () => {
  const src = fs.readFileSync(path.join(ROOT, "src/app/page.tsx"), "utf-8");
  assert.ok(
    !src.includes("newVideo.duration || 60"),
    "totalSecs phải để 0 khi chưa biết thời lượng, không lấy 60"
  );
});

test("handleDurationChange cập nhật joinedVideos để thanh tua không bị kẹp", () => {
  const src = fs.readFileSync(path.join(ROOT, "src/app/page.tsx"), "utf-8");
  const start = src.indexOf("const handleDurationChange");
  const body = src.slice(start, start + 3000);
  assert.ok(
    body.includes("setJoinedVideos"),
    "handleDurationChange phải đồng bộ joinedVideos.duration/endOffset"
  );
});

test("Backend không hard-code 60.0 khi tạo transcript khởi tạo", () => {
  const javaPath = path.join(
    ROOT,
    "..",
    "backend/src/main/java/com/autocut/controller/VideoController.java"
  );
  const src = fs.readFileSync(javaPath, "utf-8");
  assert.ok(
    !src.includes(`60.0,\n                        List.of(new Sentence("S0001"`),
    "Không được tạo transcript giả 60 giây kèm câu thoại bịa"
  );
  assert.ok(src.includes("probeUploadedDuration"), "Phải đo thời lượng thật bằng ffprobe");
});
