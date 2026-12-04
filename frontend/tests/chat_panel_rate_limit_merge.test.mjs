/**
 * F06 × develop — nhánh 429 trong panel chat.
 *
 * Chỗ này là phần hoà tay duy nhất khi gộp develop vào F06: cả hai nhánh cùng
 * viết lại hàm gửi tin và cùng khối catch. Test này khoá lại việc nhánh 429
 * KHÔNG bị mất khi ai đó gộp nhánh lần nữa.
 *
 * Panel là component React, repo không có thư viện render, nên kiểm ở tầng
 * nguồn: mã phải còn đủ ba mắt xích để 429 hiện đúng câu thay vì "mất mạng".
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";

const ROOT = path.resolve(import.meta.dirname, "..");
const PANEL = path.join(ROOT, "src/components/AiAssistantChatPanel.tsx");
const src = fs.readFileSync(PANEL, "utf8");

describe("AiAssistantChatPanel — nhánh 429 sau khi gộp develop", () => {
  it("đọc 429 bằng readRateLimitError rồi ném RateLimitedInChat", () => {
    assert.match(
      src,
      /const limited = await readRateLimitError\(resp\);/,
      "phải đọc lỗi 429 từ response"
    );
    assert.match(
      src,
      /throw new RateLimitedInChat\(limited\.message\);/,
      "phải ném lỗi riêng để catch phân biệt được"
    );
  });

  it("catch phân biệt 429 với lỗi mạng", () => {
    assert.match(
      src,
      /const rateLimited = err instanceof RateLimitedInChat;/,
      "catch phải kiểm kiểu lỗi"
    );
    assert.match(
      src,
      /rateLimited\s*\n?\s*\?/,
      "thông báo phải rẽ nhánh theo rateLimited"
    );
  });

  it("câu báo 429 nói về số tin nhắn, không nói mất kết nối", () => {
    // Hai câu nằm chung một ternary `rateLimited ? ... : ...`, nên phải kiểm
    // CẤU TRÚC chứ không phải khoảng cách văn bản: câu 429 ở nhánh đúng,
    // câu "mất kết nối" chỉ được ở nhánh sai.
    const ternary = src.match(
      /text:\s*rateLimited\s*\?\s*`?⏳?([\s\S]*?)\)?`?\s*:\s*"([^"]*)"/ 
    );
    assert.ok(ternary, "phải còn ternary rẽ nhánh theo rateLimited");

    const [, whenLimited, whenOther] = ternary;
    assert.match(whenLimited, /quá nhiều tin nhắn/, "nhánh 429 phải có câu riêng");
    assert.ok(
      !/Không thể kết nối/.test(whenLimited),
      "nhánh 429 KHÔNG được chứa câu mất kết nối"
    );
    assert.match(
      whenOther,
      /Không thể kết nối tới Trợ lý AI/,
      "nhánh còn lại mới là câu mất kết nối"
    );
  });

  it("vẫn giữ luồng chatActions của develop (không ghi đè mất)", () => {
    // Updated spec (feature/chatbot_segment_edit): mọi thao tác chỉnh sửa phân đoạn đều bắt buộc
    // dừng ở trạng thái "pending" chờ người dùng xác nhận (không còn auto-apply) trước khi gọi applyChatActions.
    assert.match(
      src,
      /const nextStatus: ProposalStatus \| undefined =\s*proposedActions\.length > 0 \? "pending" : undefined;/,
      "mọi đề xuất chỉnh sửa phân đoạn phải dừng ở trạng thái pending chờ xác nhận"
    );
    assert.match(
      src,
      /const result = applyChatActions\(segments, (?:target|pendingMsg)\.proposedActions, \{/,
      "phải còn gọi applyChatActions khi người dùng xác nhận"
    );
    assert.match(
      src,
      /proposalStatus: "superseded" as ProposalStatus,/,
      "đề xuất cũ phải được đánh dấu superseded (không phải cancelled)"
    );
    assert.match(src, /canUndo=\{undoStack\.length > 0\}|canUndo = false,/, "phải còn nút Hoàn tác");
  });

  it("vẫn giữ phần đếm ngược của F06", () => {
    // `rateLimitWaitSeconds` xuất hiện nhiều nơi; khoá vào khai báo prop và
    // giá trị mặc định, vì đó là chỗ bị mất khi gộp ẩu.
    assert.match(
      src,
      /rateLimitWaitSeconds\?: number;/,
      "phải còn khai báo prop nhận số giây"
    );
    assert.match(
      src,
      /rateLimitWaitSeconds = 0,/,
      "phải còn giá trị mặc định"
    );
    assert.match(
      src,
      /disabled=\{isAnalyzing \|\| rateLimitWaitSeconds > 0\}/,
      "nút Phân tích phải bị khoá khi còn phải chờ"
    );
    assert.match(src, /describeRetryAfter\(rateLimitWaitSeconds\)/, "phải còn hiển thị thời gian chờ");
  });

  it("không còn dấu vết xung đột", () => {
    for (const marker of ["<<<<<<<", ">>>>>>>", "\n=======\n"]) {
      assert.ok(
        !src.includes(marker),
        `file còn marker xung đột: ${JSON.stringify(marker)}`
      );
    }
  });
});
