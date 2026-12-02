/**
 * Chọn thời lượng (giây) cho video vừa upload.
 *
 * Thứ tự ưu tiên — số đo thật luôn thắng số suy đoán:
 *   1. `detected`  — đo tại máy bằng `probeDuration` (chính xác nhất, có ngay trước khi gửi)
 *   2. `backend`   — backend đo bằng ffprobe trên tệp vừa lưu
 *   3. `transcript`— thời lượng trong transcript (chỉ đáng tin khi transcript đã bóc băng thật)
 *   4. 0           — chưa biết; trình phát sẽ tự cập nhật khi đọc được metadata
 *
 * Trả 0 thay vì 60: con số 60 cũ bị hard-code đã khiến thanh tua của mọi video
 * mới upload bị chặn ở giây 60.
 */
export function resolveUploadedDuration(
  detected?: number | null,
  backend?: number | null,
  transcript?: number | null
): number {
  for (const candidate of [detected, backend, transcript]) {
    if (typeof candidate === "number" && Number.isFinite(candidate) && candidate > 0) {
      return Number(candidate.toFixed(1));
    }
  }
  return 0;
}
