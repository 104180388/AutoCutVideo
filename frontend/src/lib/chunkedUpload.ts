import { BACKEND_ORIGIN, apiFetch } from "./http.ts";

/** AD-5: backend trả { error: { code, message } }; client cũ trả { error: "..." }. */
function extractErrorMessage(body: unknown, fallback: string): string {
  if (!body || typeof body !== "object") return fallback;
  const err = (body as { error?: unknown }).error;
  if (typeof err === "string" && err.trim()) return err;
  if (err && typeof err === "object") {
    const message = (err as { message?: unknown }).message;
    if (typeof message === "string" && message.trim()) return message;
  }
  const legacy = (body as { errorCode?: unknown }).errorCode;
  if (typeof legacy === "string" && legacy.trim()) return legacy;
  return fallback;
}

export const ALLOWED_VIDEO_EXTENSIONS = [".mp4", ".mov", ".mkv", ".webm", ".m4v"];
export const DEFAULT_MAX_UPLOAD_BYTES = 10 * 1024 * 1024 * 1024; // 10 GB
const FINGERPRINT_SAMPLE_BYTES = 64 * 1024 * 1024; // 64 MB
const MAX_PART_RETRIES = 5;
const PRESIGN_BATCH_SIZE = 20;
const UPLOAD_CONCURRENCY = 4;

export interface UploadProgressInfo {
  loaded: number;
  total: number;
  percent: number;
  speedBps: number;
  etaSec: number;
  resumedFromPercent?: number;
}

export interface UploadCompleteInfo {
  videoId: number;
  jobId: string | null;
  status: string;
  eventsUrl?: string;
}

export interface InitUploadResponse {
  uploadId: string;
  partSize: number;
  totalParts: number;
  completedParts: number[];
  resumed: boolean;
}

export interface PresignPartItem {
  partNumber: number;
  url: string;
  expiresAt: string;
}

export type FetchLike = (input: string, init?: RequestInit) => Promise<Response>;
export type UploadPartFn = (
  url: string,
  chunk: Blob,
  onProgress: (loadedBytes: number) => void,
  signal: AbortSignal
) => Promise<void>;

export interface ChunkedUploaderOptions {
  file: File;
  onProgress?: (info: UploadProgressInfo) => void;
  onPause?: () => void;
  fetchFn?: FetchLike;
  uploadPartFn?: UploadPartFn;
  retryBaseDelayMs?: number;
  maxBytes?: number;
}

export function validateVideoFile(
  file: { name: string; size: number; type: string },
  maxBytes = DEFAULT_MAX_UPLOAD_BYTES
): string | null {
  const lowerName = (file.name || "").trim().toLowerCase();
  const hasValidExt = ALLOWED_VIDEO_EXTENSIONS.some((ext) => lowerName.endsWith(ext));
  const hasValidMime = !file.type || file.type.toLowerCase().startsWith("video/");
  if (!hasValidExt || !hasValidMime) {
    return "Tệp không phải định dạng video hợp lệ (.mp4, .mov, .mkv, .webm, .m4v).";
  }
  if (file.size <= 0) {
    return "Tệp video rỗng.";
  }
  if (file.size > maxBytes) {
    return "Kích thước tệp vượt quá giới hạn cho phép.";
  }
  return null;
}

async function sha256Hex(buffer: ArrayBuffer): Promise<string> {
  const hashBuffer = await crypto.subtle.digest("SHA-256", buffer);
  return Array.from(new Uint8Array(hashBuffer))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export async function computeFastFingerprint(file: Blob, fileName?: string): Promise<string> {
  const name = fileName ?? (file instanceof File ? file.name : "video.mp4");
  if (typeof crypto !== "undefined" && crypto.subtle) {
    const headSlice = file.slice(0, Math.min(file.size, FINGERPRINT_SAMPLE_BYTES));
    const headBuf = await headSlice.arrayBuffer();
    const headHex = await sha256Hex(headBuf);
    const composite = new TextEncoder().encode(`${headHex}:${file.size}:${name}`);
    return sha256Hex(composite.buffer);
  }
  const lastMod = file instanceof File ? file.lastModified : 0;
  return `${name}:${file.size}:${lastMod}`.slice(0, 64);
}

function defaultUploadPartWithXhr(
  url: string,
  chunk: Blob,
  onProgress: (loadedBytes: number) => void,
  signal: AbortSignal
): Promise<void> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("PUT", url, true);

    const onAbort = () => {
      xhr.abort();
      reject(new DOMException("Upload aborted", "AbortError"));
    };
    if (signal.aborted) {
      onAbort();
      return;
    }
    signal.addEventListener("abort", onAbort, { once: true });

    xhr.upload.onprogress = (ev) => {
      if (ev.lengthComputable) {
        onProgress(ev.loaded);
      }
    };
    xhr.onload = () => {
      signal.removeEventListener("abort", onAbort);
      if (xhr.status >= 200 && xhr.status < 300) {
        onProgress(chunk.size);
        resolve();
      } else {
        reject(new Error(`HTTP ${xhr.status} khi tải khúc lên R2`));
      }
    };
    xhr.onerror = () => {
      signal.removeEventListener("abort", onAbort);
      reject(new Error("Lỗi kết nối mạng khi tải khúc lên R2"));
    };
    xhr.send(chunk);
  });
}

export class ChunkedUploader {
  private readonly file: File;
  private readonly onProgress?: (info: UploadProgressInfo) => void;
  private readonly onPause?: () => void;
  private readonly fetchFn: FetchLike;
  private readonly uploadPartFn: UploadPartFn;
  private readonly retryBaseDelayMs: number;
  private readonly maxBytes: number;

  private uploadId: string | null = null;
  private fingerprint: string | null = null;
  private paused = false;
  private cancelled = false;
  private abortController = new AbortController();
  private resumeWaiters: Array<() => void> = [];
  private activePartsLoaded = new Map<number, number>();
  private completedBytes = 0;
  private startTimeMs = 0;

  constructor(options: ChunkedUploaderOptions) {
    this.file = options.file;
    this.onProgress = options.onProgress;
    this.onPause = options.onPause;
    this.fetchFn = options.fetchFn ?? apiFetch;
    this.uploadPartFn = options.uploadPartFn ?? defaultUploadPartWithXhr;
    this.retryBaseDelayMs = options.retryBaseDelayMs ?? 1000;
    this.maxBytes = options.maxBytes ?? DEFAULT_MAX_UPLOAD_BYTES;
  }

  pause(): void {
    if (this.paused || this.cancelled) return;
    this.paused = true;
    this.abortController.abort();
    this.onPause?.();
  }

  resume(): void {
    if (!this.paused || this.cancelled) return;
    this.paused = false;
    this.abortController = new AbortController();
    const waiters = this.resumeWaiters.splice(0);
    waiters.forEach((resolve) => resolve());
  }

  async cancel(): Promise<void> {
    this.cancelled = true;
    this.paused = false;
    this.abortController.abort();
    const waiters = this.resumeWaiters.splice(0);
    waiters.forEach((resolve) => resolve());

    if (this.uploadId) {
      await this.fetchFn(`${BACKEND_ORIGIN}/api/v1/uploads/${this.uploadId}`, {
        method: "DELETE",
      }).catch(() => {});
    }
    this.clearStoredUploadId();
  }

  async start(): Promise<UploadCompleteInfo> {
    const validationError = validateVideoFile(this.file, this.maxBytes);
    if (validationError) {
      throw new Error(validationError);
    }

    this.cancelled = false;
    this.paused = false;
    this.startTimeMs = Date.now();
    this.fingerprint = await computeFastFingerprint(this.file, this.file.name);

    const initRes = await this.initOrResumeSession();
    this.uploadId = initRes.uploadId;
    this.storeUploadId(initRes.uploadId);

    const completedSet = new Set<number>(initRes.completedParts || []);
    const partSize = initRes.partSize;
    const totalParts = initRes.totalParts;

    // TS2802: tsconfig không khai báo "target" nên không lặp trực tiếp trên Set được.
    // Dùng forEach thay vì hạ chuẩn biên dịch.
    this.completedBytes = 0;
    completedSet.forEach((partNo) => {
      this.completedBytes += this.getPartByteLength(partNo, partSize);
    });
    const resumedFromPercent =
      initRes.resumed && this.file.size > 0
        ? Math.round((this.completedBytes / this.file.size) * 100)
        : undefined;
    this.emitProgress(resumedFromPercent);

    const missingParts: number[] = [];
    for (let p = 1; p <= totalParts; p++) {
      if (!completedSet.has(p)) {
        missingParts.push(p);
      }
    }

    if (missingParts.length > 0) {
      await this.uploadMissingParts(missingParts, partSize);
    }

    if (this.cancelled) {
      throw new Error("Đã huỷ tải lên.");
    }

    const completeRes = await this.fetchFn(
      `${BACKEND_ORIGIN}/api/v1/uploads/${this.uploadId}/complete`,
      { method: "POST" }
    );
    if (!completeRes.ok) {
      const errBody = await completeRes.json().catch(() => ({}));
      throw new Error(
        extractErrorMessage(errBody, `Hoàn tất upload thất bại (HTTP ${completeRes.status})`)
      );
    }

    this.clearStoredUploadId();
    return (await completeRes.json()) as UploadCompleteInfo;
  }

  private async initOrResumeSession(): Promise<InitUploadResponse> {
    const res = await this.fetchFn(`${BACKEND_ORIGIN}/api/v1/uploads`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        fileName: this.file.name,
        fileSize: this.file.size,
        contentType: this.file.type || "video/mp4",
        fingerprint: this.fingerprint,
      }),
    });

    if (!res.ok) {
      const errBody = await res.json().catch(() => ({}));
      const msg = extractErrorMessage(errBody, `Không thể khởi tạo upload (HTTP ${res.status})`);
      throw new Error(msg);
    }
    return (await res.json()) as InitUploadResponse;
  }

  private async uploadMissingParts(missingParts: number[], partSize: number): Promise<void> {
    const urlMap = new Map<number, string>();
    for (let i = 0; i < missingParts.length; i += PRESIGN_BATCH_SIZE) {
      const batch = missingParts.slice(i, i + PRESIGN_BATCH_SIZE);
      const batchUrls = await this.requestPresignedUrls(batch);
      for (const item of batchUrls) {
        urlMap.set(item.partNumber, item.url);
      }
    }

    let cursor = 0;
    const worker = async () => {
      while (cursor < missingParts.length) {
        if (this.cancelled) return;
        await this.waitIfPaused();
        if (this.cancelled) return;

        const idx = cursor++;
        if (idx >= missingParts.length) return;
        const partNo = missingParts[idx];
        const url = urlMap.get(partNo);
        if (!url) {
          throw new Error(`Thiếu presigned URL cho khúc #${partNo}`);
        }
        await this.uploadPartWithRetry(partNo, partSize, url);
      }
    };

    const workers = Array.from(
      { length: Math.min(UPLOAD_CONCURRENCY, missingParts.length) },
      () => worker()
    );
    await Promise.all(workers);
  }

  private async requestPresignedUrls(partNumbers: number[]): Promise<PresignPartItem[]> {
    const res = await this.fetchFn(
      `${BACKEND_ORIGIN}/api/v1/uploads/${this.uploadId}/parts`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ partNumbers }),
      }
    );
    if (!res.ok) {
      const errBody = await res.json().catch(() => ({}));
      throw new Error(
        extractErrorMessage(errBody, `Không thể xin presigned URL (HTTP ${res.status})`)
      );
    }
    const data = (await res.json()) as { urls: PresignPartItem[] };
    return data.urls;
  }

  private async uploadPartWithRetry(partNo: number, partSize: number, initialUrl: string): Promise<void> {
    const startByte = (partNo - 1) * partSize;
    const endByte = Math.min(this.file.size, startByte + partSize);
    const chunk = this.file.slice(startByte, endByte);
    let url = initialUrl;

    for (let attempt = 1; attempt <= MAX_PART_RETRIES; attempt++) {
      if (this.cancelled) return;
      await this.waitIfPaused();
      if (this.cancelled) return;

      try {
        await this.uploadPartFn(
          url,
          chunk,
          (loaded) => {
            this.activePartsLoaded.set(partNo, loaded);
            this.emitProgress();
          },
          this.abortController.signal
        );
        this.activePartsLoaded.delete(partNo);
        this.completedBytes += chunk.size;
        this.emitProgress();
        return;
      } catch (err) {
        this.activePartsLoaded.delete(partNo);
        if (this.cancelled) return;
        if (this.paused) {
          attempt--;
          continue;
        }
        if (attempt >= MAX_PART_RETRIES) {
          throw err instanceof Error ? err : new Error(String(err));
        }
        const delay = this.retryBaseDelayMs * Math.pow(2, attempt - 1);
        await new Promise((r) => setTimeout(r, delay));
        const refreshed = await this.requestPresignedUrls([partNo]).catch(() => []);
        if (refreshed.length > 0) {
          url = refreshed[0].url;
        }
      }
    }
  }

  private async waitIfPaused(): Promise<void> {
    if (!this.paused) return;
    await new Promise<void>((resolve) => {
      this.resumeWaiters.push(resolve);
    });
  }

  private getPartByteLength(partNo: number, partSize: number): number {
    const start = (partNo - 1) * partSize;
    return Math.max(0, Math.min(this.file.size, start + partSize) - start);
  }

  private emitProgress(resumedFromPercent?: number): void {
    if (!this.onProgress) return;
    let inFlight = 0;
    this.activePartsLoaded.forEach((v) => {
      inFlight += v;
    });
    const loaded = Math.min(this.file.size, this.completedBytes + inFlight);
    const total = this.file.size;
    const percent = total > 0 ? Math.min(100, Math.round((loaded / total) * 100)) : 0;
    const elapsedSec = Math.max(0.1, (Date.now() - this.startTimeMs) / 1000);
    const speedBps = loaded / elapsedSec;
    const etaSec = speedBps > 0 ? Math.round((total - loaded) / speedBps) : 0;

    this.onProgress({
      loaded,
      total,
      percent,
      speedBps,
      etaSec,
      resumedFromPercent,
    });
  }

  private storeUploadId(uploadId: string): void {
    if (typeof localStorage !== "undefined" && this.fingerprint) {
      localStorage.setItem(`autocut_upload_${this.fingerprint}`, uploadId);
    }
  }

  private clearStoredUploadId(): void {
    if (typeof localStorage !== "undefined" && this.fingerprint) {
      localStorage.removeItem(`autocut_upload_${this.fingerprint}`);
    }
  }
}
