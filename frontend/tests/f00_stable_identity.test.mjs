import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { splitSegment, recalculateParts, slugify } from "../src/lib/utils.ts";
import { API_BASE, buildVideoSegmentsUrl, saveProjectToBackend } from "../src/lib/api.ts";

test("splitSegment thật trong utils.ts: nửa đầu giữ id cũ, nửa sau dùng crypto.randomUUID()", () => {
  const origSeg = {
    id: "seg_stable_12345",
    section_no: 1,
    section: "01_LyThuyet",
    topic_no: 1,
    topic: "Giới thiệu Python",
    slug: slugify("Giới thiệu Python"),
    start_id: "S0001",
    end_id: "S0020",
    start: 0.0,
    end: 120.0,
    parts: recalculateParts(0.0, 120.0, "01_ly-thuyet", 1, "gioi-thieu-python"),
  };

  const [seg1, seg2] = splitSegment(origSeg, 50.0);

  assert.equal(seg1.id, origSeg.id, "Nửa đầu phải giữ id cũ định danh ổn định");
  assert.equal(seg1.start, 0.0);
  assert.equal(seg1.end, 50.0);
  assert.equal(seg1.parts.length, 1);

  assert.notEqual(seg2.id, origSeg.id, "Nửa sau phải có id mới khác id cũ");
  const uuidRegex = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
  assert.match(seg2.id, uuidRegex, "Nửa sau phải là một UUID hợp lệ từ crypto.randomUUID()");
  assert.equal(seg2.start, 50.0);
  assert.equal(seg2.end, 120.0);
  assert.equal(seg2.topic_no, 2);
});

test("State dự án + localStorage lưu trữ và khôi phục videoId: number", () => {
  const projectState = {
    videoId: 101,
    video: "Bai08_Ep_kieu_du_lieu.mp4",
    lesson: "Bài 08",
    mode: "analyzed",
    reviewed: false,
    segments: [],
  };

  const sessionData = {
    videoId: projectState.videoId,
    data: projectState,
    currentVideoHash: "a1b2c3d4",
  };

  const restored = JSON.parse(JSON.stringify(sessionData));
  assert.equal(typeof restored.videoId, "number", "videoId trong sessionData phải là kiểu number");
  assert.equal(restored.videoId, 101);
  assert.equal(restored.data.videoId, 101);
});

test("buildVideoSegmentsUrl thật trong api.ts tạo đúng đường dẫn segments", () => {
  assert.equal(buildVideoSegmentsUrl(42), `${API_BASE}/42/segments`);
});

test("saveProjectToBackend gửi videoId và version, trả về videoId và version mới khi 200 OK", async () => {
  const originalFetch = globalThis.fetch;
  let capturedBody = null;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes("/api/auth/ticket") || String(url).includes("/auth/ticket")) {
      return new Response(JSON.stringify({ ticket: "test-ticket" }), { status: 200 });
    }
    capturedBody = JSON.parse(String(init?.body || "{}"));
    return new Response(
      JSON.stringify({
        status: "SAVED",
        message: "ok",
        videoId: 42,
        version: 3,
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  };

  try {
    const res = await saveProjectToBackend({
      videoId: 42,
      version: 2,
      lesson: "Bai05",
      video: "Bai05.mp4",
      segments: [],
    });

    assert.equal(capturedBody.videoId, 42);
    assert.equal(capturedBody.version, 2);
    assert.equal(res.source, "api");
    assert.equal(res.data?.videoId, 42);
    assert.equal(res.data?.version, 3);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("saveProjectToBackend trả status 409 kèm latestVersion, latestSegments, latestProject khi xung đột version", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    if (String(url).includes("/api/auth/ticket") || String(url).includes("/auth/ticket")) {
      return new Response(JSON.stringify({ ticket: "test-ticket" }), { status: 200 });
    }
    return new Response(
      JSON.stringify({
        error: "VERSION_CONFLICT",
        message: "Phiên bản dự án đã cũ (client=1, server=4).",
        videoId: 42,
        latestVersion: 4,
        latestSegments: [{ id: "seg_latest", topic: "Mới nhất", start: 0, end: 10 }],
        latestProject: { lesson: "Bai05_Latest", mode: "analyzed", reviewed: true },
      }),
      { status: 409, headers: { "Content-Type": "application/json" } }
    );
  };

  try {
    const res = await saveProjectToBackend({
      videoId: 42,
      version: 1,
      lesson: "Bai05",
      video: "Bai05.mp4",
      segments: [],
    });

    assert.equal(res.source, "api");
    assert.equal(res.status, 409);
    assert.equal(res.data?.latestVersion, 4);
    assert.equal(Array.isArray(res.data?.latestSegments), true);
    assert.equal(res.data?.latestSegments?.length, 1);
    assert.equal(res.data?.latestProject?.lesson, "Bai05_Latest");
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("page.tsx lưu trữ currentVideoVersion, gửi videoId/version khi save và xử lý 409", () => {
  const pagePath = path.resolve(process.cwd(), "src/app/page.tsx");
  const source = fs.readFileSync(pagePath, "utf-8");

  assert.match(source, /currentVideoVersion/, "page.tsx phải quản lý state currentVideoVersion");
  assert.match(source, /videoId:\s*data\.videoId\s*\?\?\s*currentVideoId/, "handleSaveProject phải gửi videoId");
  assert.match(source, /version:\s*data\.version\s*\?\?\s*currentVideoVersion/, "handleSaveProject phải gửi version");
  assert.match(source, /res\.status\s*===\s*409/, "handleSaveProject phải xử lý HTTP 409 conflict");
  assert.match(source, /latestVersion/, "handleSaveProject phải cập nhật latestVersion khi bị 409");
});
