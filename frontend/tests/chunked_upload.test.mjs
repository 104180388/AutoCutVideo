import test from "node:test";
import assert from "node:assert/strict";
import { validateVideoFile, ChunkedUploader } from "../src/lib/chunkedUpload.ts";

test("validateVideoFile từ chối .pdf và chấp nhận .mp4", () => {
  const errPdf = validateVideoFile({ name: "baigiang.pdf", size: 1024, type: "application/pdf" });
  assert.ok(errPdf !== null);

  const errMp4 = validateVideoFile({ name: "baigiang.mp4", size: 1024, type: "video/mp4" });
  assert.equal(errMp4, null);
});

test("Ngắt mạng ở 60% (6/10 parts), nối lại phải tiếp tục từ part 7 chứ không upload lại từ đầu", async () => {
  const partSize = 1024;
  const totalParts = 10;
  const fileBytes = new Uint8Array(partSize * totalParts);
  const fakeFile = new File([fileBytes], "lecture_60pct.mp4", { type: "video/mp4" });

  // Trạng thái giả lập trên R2
  const serverCompletedParts = new Set();
  const uploadedPartNumbersRun1 = [];
  const uploadedPartNumbersRun2 = [];

  const makeFetchMock = () => async (url, init) => {
    if (url.endsWith("/api/v1/uploads") && init?.method === "POST") {
      const completed = Array.from(serverCompletedParts).sort((a, b) => a - b);
      return new Response(
        JSON.stringify({
          uploadId: "up-60pct",
          partSize,
          totalParts,
          completedParts: completed,
          resumed: completed.length > 0,
        }),
        { status: completed.length > 0 ? 200 : 201 }
      );
    }
    if (url.includes("/parts") && init?.method === "POST") {
      const { partNumbers } = JSON.parse(init.body);
      return new Response(
        JSON.stringify({
          urls: partNumbers.map((p) => ({
            partNumber: p,
            url: `https://r2.mock/part/${p}`,
            expiresAt: new Date(Date.now() + 3600_000).toISOString(),
          })),
        }),
        { status: 200 }
      );
    }
    if (url.includes("/complete") && init?.method === "POST") {
      return new Response(
        JSON.stringify({ videoId: 99, jobId: "job-99", status: "UPLOADED" }),
        { status: 200 }
      );
    }
    return new Response(JSON.stringify({ error: "Not found" }), { status: 404 });
  };

  // Lần 1: Upload tới 60% (parts 1..6), sau đó ngắt mạng ở part >= 7
  const uploader1 = new ChunkedUploader({
    file: fakeFile,
    fetchFn: makeFetchMock(),
    retryBaseDelayMs: 1,
    uploadPartFn: async (url, chunk, onProgress) => {
      const partNo = Number(url.split("/").pop());
      if (partNo <= 6) {
        uploadedPartNumbersRun1.push(partNo);
        serverCompletedParts.add(partNo);
        onProgress(chunk.size);
      } else {
        throw new Error("Mất kết nối mạng tại 60%");
      }
    },
  });

  await assert.rejects(() => uploader1.start(), /Mất kết nối mạng/);
  assert.deepEqual(
    Array.from(serverCompletedParts).sort((a, b) => a - b),
    [1, 2, 3, 4, 5, 6]
  );

  // Lần 2: Có mạng trở lại -> resume tiếp tục từ part 7 (KHÔNG upload lại 1..6)
  let firstProgress = null;
  const uploader2 = new ChunkedUploader({
    file: fakeFile,
    fetchFn: makeFetchMock(),
    retryBaseDelayMs: 1,
    onProgress: (info) => {
      if (firstProgress === null) firstProgress = info;
    },
    uploadPartFn: async (url, chunk, onProgress) => {
      const partNo = Number(url.split("/").pop());
      uploadedPartNumbersRun2.push(partNo);
      serverCompletedParts.add(partNo);
      onProgress(chunk.size);
    },
  });

  const completeRes = await uploader2.start();
  assert.equal(completeRes.videoId, 99);
  assert.equal(firstProgress.resumedFromPercent, 60);
  assert.deepEqual(
    uploadedPartNumbersRun2.sort((a, b) => a - b),
    [7, 8, 9, 10],
    "Lần 2 chỉ được upload các part còn thiếu 7..10, tuyệt đối không làm lại 1..6"
  );
});

test("AD-5: đọc được thông điệp lỗi ở cả 3 định dạng backend", async () => {
  // Backend mới: { error: { code, message } }
  const modern = { error: { code: "AUTH_REQUIRED", message: "Cần đăng nhập để tải video lên" } };
  // Backend cũ: { errorCode, error }
  const legacy = { errorCode: "FILE_TOO_LARGE", error: "Kích thước tệp vượt quá giới hạn" };
  // Rác: không phải JSON hợp lệ
  const junk = {};

  const calls = [modern, legacy, junk];
  let idx = 0;
  const fetchFn = async () => {
    const body = calls[idx++];
    return new Response(JSON.stringify(body), { status: 400 });
  };

  const file = new Blob([new Uint8Array(16)], { type: "video/mp4" });
  Object.defineProperty(file, "name", { value: "a.mp4" });
  const uploader = new ChunkedUploader({ file, fetchFn, retryBaseDelayMs: 1 });

  await assert.rejects(() => uploader.start(), /Cần đăng nhập để tải video lên/);
});
