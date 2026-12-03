import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import {
  TIMELINE_ACTIONS_TOOL,
  applyChatActions,
  buildChatSystemPrompt,
  classifyConfirmationIntent,
  describeChatAction,
  parseChatActionsResponse,
  parseGroqChatMessage,
  selectRelevantTranscript,
  shouldRequireConfirmation,
} from "../src/lib/chatActions.ts";

const FRONTEND_ROOT = path.resolve(import.meta.dirname, "..");

function makeSegments() {
  return [
    {
      id: "seg_1",
      section_no: 1,
      section: "01_GioiThieu",
      topic_no: 1,
      topic: "Giới thiệu khóa học",
      slug: "gioi-thieu-khoa-hoc",
      start_id: "S0001",
      end_id: "S0002",
      start: 0,
      end: 30,
      parts: [{ part: 1, start: 0, end: 30, file: "01_GioiThieu/01_gioi-thieu-khoa-hoc.mp4" }],
    },
    {
      id: "seg_2",
      section_no: 1,
      section: "01_GioiThieu",
      topic_no: 2,
      topic: "Cài đặt môi trường",
      slug: "cai-dat-moi-truong",
      start_id: "S0003",
      end_id: "S0004",
      start: 30,
      end: 70,
      parts: [{ part: 1, start: 30, end: 70, file: "01_GioiThieu/02_cai-dat-moi-truong.mp4" }],
    },
    {
      id: "seg_3",
      section_no: 1,
      section: "01_GioiThieu",
      topic_no: 3,
      topic: "Chạy thử dự án đầu tiên",
      slug: "chay-thu-du-an-dau-tien",
      start_id: "S0005",
      end_id: "S0006",
      start: 70,
      end: 120,
      parts: [{ part: 1, start: 70, end: 120, file: "01_GioiThieu/03_chay-thu-du-an-dau-tien.mp4" }],
    },
    {
      id: "seg_4",
      section_no: 2,
      section: "02_TongKet",
      topic_no: 4,
      topic: "Tổng kết bài học",
      slug: "tong-ket-bai-hoc",
      start_id: "S0007",
      end_id: "S0008",
      start: 120,
      end: 160,
      parts: [{ part: 1, start: 120, end: 160, file: "02_TongKet/04_tong-ket-bai-hoc.mp4" }],
    },
  ];
}

function makeSentences() {
  return [
    { id: "S0001", start: 0, end: 14, text: "Xin chào các bạn đến với khóa học AutoCut." },
    { id: "S0002", start: 15, end: 29.5, text: "Hôm nay ta tìm hiểu tổng quan quy trình cắt video." },
    { id: "S0003", start: 30, end: 50, text: "Bước đầu tiên là cài đặt Node.js và Java." },
    { id: "S0004", start: 51, end: 69.5, text: "Kiểm tra biến môi trường trước khi chạy." },
    { id: "S0005", start: 70, end: 95, text: "Bây giờ ta khởi chạy dự án mẫu trên máy." },
    { id: "S0006", start: 96, end: 119.5, text: "Nếu trình duyệt mở trang chủ là thành công." },
    { id: "S0007", start: 120, end: 140, text: "Tổng kết lại các khái niệm về lập trình hàm nâng cao." },
    { id: "S0008", start: 141, end: 159.5, text: "Hẹn gặp lại các bạn ở bài tiếp theo." },
  ];
}

describe("parseChatActionsResponse", () => {
  it("extracts merge_segments action, resolves segmentIds, and strips autocut-actions block from reply", () => {
    const segments = makeSegments();
    const rawReply = [
      "Mình đề xuất gộp phân đoạn #2 và #3 thành 1 đoạn liên tục (00:30 – 02:00). Bạn xác nhận thực hiện nhé?",
      "",
      "```autocut-actions",
      '[{"type":"merge_segments","fromIndex":2,"toIndex":3,"newTopic":"Cài đặt và chạy thử dự án"}]',
      "```",
    ].join("\n");

    const parsed = parseChatActionsResponse(rawReply, segments, { totalDuration: 160 });
    assert.equal(parsed.cleanReply.includes("autocut-actions"), false);
    assert.match(parsed.cleanReply, /Mình đề xuất gộp phân đoạn #2 và #3/);
    assert.equal(parsed.actions.length, 1);
    assert.equal(parsed.actions[0].type, "merge_segments");
    assert.deepEqual(parsed.actions[0].segmentIds, ["seg_2", "seg_3"]);
    assert.equal(parsed.actions[0].newTopic, "Cài đặt và chạy thử dự án");
    assert.equal(parsed.rejectedReasons.length, 0);

    // Rejects lazy placeholder newTopic so merge does not overwrite with "Tên gọn" / "Đoạn 2 và 3"
    const placeholderParsed = parseChatActionsResponse(
      'Gộp\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3,"newTopic":"Tên gọn"}]\n```',
      segments
    );
    assert.equal(placeholderParsed.actions[0].newTopic, undefined);

    const genericNumberParsed = parseChatActionsResponse(
      'Gộp\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3,"newTopic":"Phân đoạn 2 và 3"}]\n```',
      segments
    );
    assert.equal(genericNumberParsed.actions[0].newTopic, undefined);
  });

  it("normalizes indices array fallback and separates read-only seek actions from mutating actions", () => {
    const segments = makeSegments();
    const rawReply = [
      "Mình đề xuất gộp #2 và #3, bạn có thể nghe thử mốc 01:10 trước khi xác nhận.",
      "```autocut-actions",
      JSON.stringify([
        { type: "merge_segments", indices: [2, 3] },
        { type: "seek", time: 70, label: "Điểm nối #2 & #3" },
      ]),
      "```",
    ].join("\n");

    const parsed = parseChatActionsResponse(rawReply, segments, { totalDuration: 160 });
    assert.equal(parsed.actions.length, 1);
    assert.deepEqual(parsed.actions[0].segmentIds, ["seg_2", "seg_3"]);
    assert.equal(parsed.seekActions.length, 1);
    assert.equal(parsed.seekActions[0].time, 70);
    assert.equal(parsed.seekActions[0].label, "Điểm nối #2 & #3");
  });

  it("handles malformed JSON gracefully without throwing and strips the raw fence", () => {
    const segments = makeSegments();
    const rawReply = "Gợi ý sửa đoạn 2.\n```autocut-actions\n{not valid json\n```";
    const parsed = parseChatActionsResponse(rawReply, segments);
    assert.equal(parsed.cleanReply, "Gợi ý sửa đoạn 2.");
    assert.deepEqual(parsed.actions, []);
    assert.deepEqual(parsed.seekActions, []);
    assert.equal(parsed.hasUnclosedActionBlock, false);
  });

  it("strips unclosed truncated autocut-actions block and flags hasUnclosedActionBlock", () => {
    const segments = makeSegments();
    const truncatedReply =
      'Mình đề xuất gộp phân đoạn #2 và #3.\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2';
    const parsed = parseChatActionsResponse(truncatedReply, segments);
    assert.equal(parsed.cleanReply, "Mình đề xuất gộp phân đoạn #2 và #3.");
    assert.deepEqual(parsed.actions, []);
    assert.equal(parsed.hasUnclosedActionBlock, true);
  });

  it("parseGroqChatMessage extracts native timeline_actions tool_calls cleanly and never leaks raw JSON to user", () => {
    const segments = makeSegments();
    assert.equal(TIMELINE_ACTIONS_TOOL.function.name, "timeline_actions");

    // 1. Standard native tool call with null content (typical Groq gpt-oss-20b output)
    const nativeToolMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Dời mốc kết thúc phân đoạn #2 về 01:07 để chuyển 3 giây cuối sang đầu phân đoạn #3.",
              confirm: false,
              actions: [
                { type: "adjust_boundary", segmentIndex: 2, edge: "end", deltaSeconds: -3, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };

    const parsedNative = parseGroqChatMessage(nativeToolMsg, segments, { totalDuration: 160 });
    assert.equal(parsedNative.actions.length, 1);
    assert.equal(parsedNative.actions[0].type, "adjust_boundary");
    assert.equal(parsedNative.llmRequestedConfirm, false);
    assert.match(parsedNative.cleanReply, /Dời mốc kết thúc phân đoạn #2/);
    assert.equal(parsedNative.cleanReply.includes("autocut-actions"), false);
    assert.equal(parsedNative.cleanReply.includes('"adjust_boundary"'), false);

    // 2. Model returned ONLY a raw ```autocut-actions``` block with zero prose:
    // cleanReply MUST synthesize a concise Vietnamese fallback, NEVER returning the raw JSON block!
    const jsonOnlyMsg = {
      content:
        '```autocut-actions\n[{"type":"adjust_boundary","segmentIndex":2,"edge":"end","newTime":67,"syncNeighbor":true,"confirm":false}]\n```',
    };
    const parsedJsonOnly = parseGroqChatMessage(jsonOnlyMsg, segments, { totalDuration: 160 });
    assert.equal(parsedJsonOnly.actions.length, 1);
    assert.equal(parsedJsonOnly.cleanReply.includes("autocut-actions"), false);
    assert.equal(parsedJsonOnly.cleanReply.includes("adjust_boundary"), false);
    assert.ok(parsedJsonOnly.cleanReply.length > 10, "Must provide a concise Vietnamese summary instead of empty/raw JSON");

    // 3. Model truncated an unclosed ```json action block or dumped bare action JSON:
    // cleanReply must NEVER leak raw JSON syntax to the user.
    const unclosedJsonMsg = {
      content:
        'Dời mốc phân đoạn #2 nhé.\n```json\n[{"type":"adjust_boundary","segmentIndex":2,"edge":"end"',
    };
    const parsedUnclosed = parseGroqChatMessage(unclosedJsonMsg, segments, { totalDuration: 160 });
    assert.equal(parsedUnclosed.cleanReply, "Dời mốc phân đoạn #2 nhé.");
    assert.equal(parsedUnclosed.cleanReply.includes("adjust_boundary"), false);

    const bareJsonMsg = {
      content: '[{"type":"merge_segments","fromIndex":1,"toIndex":2}]',
    };
    const parsedBare = parseGroqChatMessage(bareJsonMsg, segments, { totalDuration: 160 });
    assert.equal(parsedBare.cleanReply, "");
  });

  it("deduplicates merge_segments, split_segment, rename_segment, and delete_segment across tool_calls and legacy content so valid actions never fail on apply", () => {
    const segments = makeSegments();

    // 1. Model outputs BOTH legacy ```autocut-actions``` in content AND native tool_calls for the same merge_segments
    const bothMergeMsg = {
      content:
        'Gộp đoạn 1 và đoạn 2 nhé?\n```autocut-actions\n[{"type":"merge_segments","fromIndex":1,"toIndex":2}]\n```',
      tool_calls: [
        {
          id: "call_merge_1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Gộp đoạn 1 và đoạn 2 thành Mở đầu và cài đặt. Bạn xác nhận áp dụng không?",
              confirm: true,
              actions: [
                { type: "merge_segments", fromIndex: 1, toIndex: 2, newTopic: "Mở đầu và cài đặt" },
              ],
            }),
          },
        },
      ],
    };
    const parsedBothMerge = parseGroqChatMessage(bothMergeMsg, segments, { totalDuration: 160 });
    assert.equal(parsedBothMerge.actions.length, 1, "Duplicate merge_segments across content + tool_calls must collapse to 1");
    assert.equal(parsedBothMerge.actions[0].type, "merge_segments");
    if (parsedBothMerge.actions[0].type === "merge_segments") {
      assert.equal(parsedBothMerge.actions[0].newTopic, "Mở đầu và cài đặt");
    }
    const appliedMerge = applyChatActions(segments, parsedBothMerge.actions, { totalDuration: 160 });
    assert.equal(appliedMerge.ok, true, "Deduplicated merge_segments MUST succeed on applyChatActions");

    // 2. Duplicate split_segment, rename_segment, delete_segment inside tool_calls (e.g. parallel tool calls or repeated items)
    const dupSplitMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_s1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Tách phân đoạn #2 tại 00:50. Bạn có đồng ý không?",
              confirm: true,
              actions: [
                { type: "split_segment", segmentIndex: 2, splitTime: 50 },
                { type: "split_segment", segmentIndex: 2, splitTime: 50, firstTopic: "Cài đặt", secondTopic: "Cấu hình" },
              ],
            }),
          },
        },
      ],
    };
    const parsedSplit = parseGroqChatMessage(dupSplitMsg, segments, { totalDuration: 160 });
    assert.equal(parsedSplit.actions.length, 1, "Duplicate split_segment on same target must collapse to 1");
    if (parsedSplit.actions[0].type === "split_segment") {
      assert.equal(parsedSplit.actions[0].firstTopic, "Cài đặt");
      assert.equal(parsedSplit.actions[0].secondTopic, "Cấu hình");
    }
    assert.equal(applyChatActions(segments, parsedSplit.actions, { totalDuration: 160 }).ok, true);

    const dupDeleteAndRenameMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_d1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Đổi tên #1 và xóa #4. Bạn xác nhận không?",
              confirm: true,
              actions: [
                { type: "rename_segment", segmentIndex: 1, newTopic: "Giới thiệu" },
                { type: "rename_segment", segmentIndex: 1, newTopic: "Giới thiệu AutoCut" },
                { type: "delete_segment", segmentIndex: 4 },
                { type: "delete_segment", segmentIndex: 4 },
              ],
            }),
          },
        },
      ],
    };
    const parsedDelRename = parseGroqChatMessage(dupDeleteAndRenameMsg, segments, { totalDuration: 160 });
    assert.equal(parsedDelRename.actions.length, 2, "Distinct targets (#1 rename + #4 delete) stay 2, duplicates removed");
    assert.equal(applyChatActions(segments, parsedDelRename.actions, { totalDuration: 160 }).ok, true);

    // 3. Distinct targets of same action type MUST NOT be dropped (e.g. rename #1 and rename #2)
    const distinctRenames = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_r_distinct",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Đổi tên #1 và #2. Bạn xác nhận không?",
                confirm: true,
                actions: [
                  { type: "rename_segment", segmentIndex: 1, newTopic: "Phần A" },
                  { type: "rename_segment", segmentIndex: 2, newTopic: "Phần B" },
                ],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(distinctRenames.actions.length, 2);
  });

  it("reconciles inverted adjust_boundary sign for Vietnamese start/end transfer commands", () => {
    const segments = [
      { id: "s1", topic: "Đoạn 1", start: 0, end: 85.2 },
      { id: "s2", topic: "Đoạn 2", start: 85.2, end: 160.4 },
      { id: "s3", topic: "Đoạn 3", start: 160.4, end: 251.5 },
      { id: "s4", topic: "Đoạn 4", start: 251.5, end: 351.2 },
      { id: "s5", topic: "Đoạn 5", start: 351.2, end: 442.6 },
    ];

    // Case 1: "cắt 1 giây đầu phân đoạn 5 ghép vào cuối phân đoạn 4"
    // LLM mistakenly passes deltaSeconds: -1 on #5.start -> must be corrected to +1 so #5.start & #4.end move 351.2 -> 352.2
    const invertedStartMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_inv_1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Cắt 1 giây đầu phân đoạn 5 và dời vào cuối phân đoạn 4.",
              confirm: false,
              actions: [
                { type: "adjust_boundary", segmentIndex: 5, edge: "start", deltaSeconds: -1, syncNeighbor: false },
              ],
            }),
          },
        },
      ],
    };
    const res1 = parseGroqChatMessage(invertedStartMsg, segments, {
      totalDuration: 442.6,
      userQuery: "cắt 1 giây đầu phân đoạn 5 ghép vào cuối phân đoạn 4",
    });
    assert.equal(res1.actions.length, 1);
    assert.equal(res1.actions[0].type, "adjust_boundary");
    if (res1.actions[0].type === "adjust_boundary") {
      assert.equal(res1.actions[0].deltaSeconds, 1);
      assert.equal(res1.actions[0].syncNeighbor, true);
    }
    const applied1 = applyChatActions(
      segments.map((s, i) => ({
        ...s,
        section_no: 1,
        section: "01_test",
        topic_no: i + 1,
        slug: s.id,
        start_id: "S1",
        end_id: "S2",
        parts: [{ part: 1, start: s.start, end: s.end, file: `${s.id}.mp4` }],
      })),
      res1.actions,
      { totalDuration: 442.6 }
    );
    assert.equal(applied1.ok, true);
    if (applied1.ok) {
      assert.equal(applied1.segments[3].end, 352.2);
      assert.equal(applied1.segments[4].start, 352.2);
    }

    // Case 2: Vietnamese number word "một" + wrong absolute newTime (350.2 instead of 352.2)
    const invertedWordMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_inv_2",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Lùi mốc bắt đầu phân đoạn 5 xuống 05:50.",
              confirm: false,
              actions: [
                { type: "adjust_boundary", segmentIndex: 5, edge: "start", newTime: 350.2, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const res2 = parseGroqChatMessage(invertedWordMsg, segments, {
      totalDuration: 442.6,
      userQuery: "cắt một giây đầu phân đoạn 5 rồi ghép phần bị cắt đấy vào cuối phân đoạn 4",
    });
    assert.equal(res2.actions.length, 1);
    if (res2.actions[0].type === "adjust_boundary") {
      assert.equal(res2.actions[0].deltaSeconds, 1);
      assert.equal(res2.actions[0].newTime, undefined);
    }
    assert.match(res2.cleanReply, /05:52/, "Corrected reply must reflect the real target timestamp 05:52");

    // Case 3: Reverse direction — "cắt 2 giây cuối phân đoạn 4 ghép vào đầu phân đoạn 5"
    // LLM mistakenly passes deltaSeconds: +2 on #4.end -> must be corrected to -2 (351.2 -> 349.2)
    const invertedEndMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_inv_3",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Cắt 2 giây cuối phân đoạn 4 ghép vào đầu phân đoạn 5.",
              confirm: false,
              actions: [
                { type: "adjust_boundary", segmentIndex: 4, edge: "end", deltaSeconds: 2, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const res3 = parseGroqChatMessage(invertedEndMsg, segments, {
      totalDuration: 442.6,
      userQuery: "cắt 2 giây cuối phân đoạn 4 ghép vào đầu phân đoạn 5",
    });
    assert.equal(res3.actions.length, 1);
    if (res3.actions[0].type === "adjust_boundary") {
      assert.equal(res3.actions[0].deltaSeconds, -2);
    }

    // Case 4: Already correct action is preserved untouched (no false positive)
    const alreadyCorrectMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_ok_4",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Dời ranh giới giữa đoạn 4 và 5 sang phải 1 giây (05:51 → 05:52).",
              confirm: false,
              actions: [
                { type: "adjust_boundary", segmentIndex: 5, edge: "start", deltaSeconds: 1, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const res4 = parseGroqChatMessage(alreadyCorrectMsg, segments, {
      totalDuration: 442.6,
      userQuery: "cắt 1 giây đầu phân đoạn 5 ghép vào cuối phân đoạn 4",
    });
    assert.equal(res4.cleanReply, "Dời ranh giới giữa đoạn 4 và 5 sang phải 1 giây (05:51 → 05:52).");
    if (res4.actions[0].type === "adjust_boundary") {
      assert.equal(res4.actions[0].deltaSeconds, 1);
    }
  });

  it("rejects non-adjacent merge, deleted-gap merge, and cross-video merge with clear Vietnamese reasons", () => {
    const segments = makeSegments();

    // Non-adjacent (#1 & #3 with indices array)
    const nonAdj = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"merge_segments","indices":[1,3]}]\n```',
      segments
    );
    assert.equal(nonAdj.actions.length, 0);
    assert.equal(nonAdj.rejectedReasons.length, 1);
    assert.match(nonAdj.rejectedReasons[0], /liền kề/i);

    // Deleted gap between #2 and #3 (seg_2 ends at 60, seg_3 starts at 70)
    const withGap = makeSegments();
    withGap[1].end = 60;
    const gapRes = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3}]\n```',
      withGap
    );
    assert.equal(gapRes.actions.length, 0);
    assert.match(gapRes.rejectedReasons[0], /đoạn đã xóa/i);

    // Different joined videos
    const multiVideo = makeSegments();
    multiVideo[1].videoIndex = 1;
    multiVideo[2].videoIndex = 2;
    const crossVid = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3}]\n```',
      multiVideo
    );
    assert.equal(crossVid.actions.length, 0);
    assert.match(crossVid.rejectedReasons[0], /hai video khác nhau/i);
  });
});

describe("classifyConfirmationIntent", () => {
  it("recognizes short Vietnamese and English confirmations", () => {
    for (const phrase of ["ok", "OK!", "Đồng ý", "xác nhận.", "áp dụng", "làm đi", "chốt", "yes", "confirm"]) {
      assert.equal(classifyConfirmationIntent(phrase), "confirm", `Expected confirm for "${phrase}"`);
    }
  });

  it("recognizes short cancellations", () => {
    for (const phrase of ["hủy", "huỷ!", "không", "thôi", "bỏ qua", "cancel", "no"]) {
      assert.equal(classifyConfirmationIntent(phrase), "cancel", `Expected cancel for "${phrase}"`);
    }
  });

  it("returns other when user gives modified instructions or asks follow-up questions", () => {
    for (const phrase of [
      "ok nhưng đổi tên thành Mở đầu nhé",
      "không, gộp đoạn 1 và 2 đi",
      "tại sao lại gộp hai đoạn này?",
      "lùi 2 giây thôi",
    ]) {
      assert.equal(classifyConfirmationIntent(phrase), "other", `Expected other for "${phrase}"`);
    }
  });
});

describe("applyChatActions", () => {
  it("merges adjacent segments cleanly with custom topic without mutating original array", () => {
    const segments = makeSegments();
    const snapshot = JSON.stringify(segments);
    const parsed = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3,"newTopic":"Cài đặt & Chạy thử"}]\n```',
      segments
    );

    const res = applyChatActions(segments, parsed.actions, { totalDuration: 160, sentences: makeSentences() });
    assert.equal(res.ok, true);
    if (!res.ok) return;

    assert.equal(JSON.stringify(segments), snapshot, "Input segments must not be mutated");
    assert.equal(res.segments.length, 3);
    assert.equal(res.primaryActionType, "merge");
    assert.equal(res.focusSegmentId, "seg_2");
    assert.equal(res.segments[1].id, "seg_2");
    assert.equal(res.segments[1].topic, "Cài đặt & Chạy thử");
    assert.equal(res.segments[1].start, 30);
    assert.equal(res.segments[1].end, 120);
    assert.equal(res.segments[1].start_id, "S0003");
    assert.equal(res.segments[1].end_id, "S0006");
    assert.deepEqual(
      res.segments.map((s) => s.topic_no),
      [1, 2, 3]
    );
  });

  it("rejects stale merge action if a target segment was already removed before user clicked confirm", () => {
    const original = makeSegments();
    const parsed = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3}]\n```',
      original
    );
    const afterManualDelete = original.filter((s) => s.id !== "seg_3");
    const res = applyChatActions(afterManualDelete, parsed.actions, { totalDuration: 160 });
    assert.equal(res.ok, false);
  });

  it("adjust_boundary shifts segment end back by 1s, syncs contiguous neighbor start, and updates parts/sentences", () => {
    const segments = makeSegments();
    const sentences = makeSentences();
    const parsed = parseChatActionsResponse(
      'Đề xuất lùi mốc kết thúc phân đoạn #1 về 00:29\n```autocut-actions\n[{"type":"adjust_boundary","segmentIndex":1,"edge":"end","deltaSeconds":-1}]\n```',
      segments,
      { totalDuration: 160 }
    );
    assert.equal(parsed.actions.length, 1);

    const res = applyChatActions(segments, parsed.actions, { totalDuration: 160, sentences });
    assert.equal(res.ok, true);
    if (!res.ok) return;

    assert.equal(res.segments[0].end, 29);
    assert.equal(res.segments[1].start, 29, "Contiguous neighbor start should stay synced by default");
    assert.equal(res.segments[0].parts[0].end, 29);
    assert.equal(res.segments[1].parts[0].start, 29);
  });

  it("adjust_boundary rejects moving #1.start below 0 or making duration < 1s", () => {
    const segments = makeSegments();
    const belowZero = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"adjust_boundary","segmentIndex":1,"edge":"start","deltaSeconds":-1}]\n```',
      segments,
      { totalDuration: 160 }
    );
    assert.equal(belowZero.actions.length, 0);
    assert.equal(belowZero.rejectedReasons.length, 1);

    const tooShort = parseChatActionsResponse(
      'Đề xuất\n```autocut-actions\n[{"type":"adjust_boundary","segmentIndex":1,"edge":"end","newTime":0.5}]\n```',
      segments,
      { totalDuration: 160 }
    );
    assert.equal(tooShort.actions.length, 0);
    assert.equal(tooShort.rejectedReasons.length, 1);
  });

  it("split_segment splits cleanly with custom titles, renumbers topic_no, and rejects cuts within 1s of edge", () => {
    const segments = makeSegments();
    const sentences = makeSentences();
    const parsed = parseChatActionsResponse(
      'Đề xuất tách #2 tại 50s\n```autocut-actions\n[{"type":"split_segment","segmentIndex":2,"splitTime":50,"firstTopic":"Cài đặt Node.js","secondTopic":"Cấu hình biến môi trường"}]\n```',
      segments,
      { totalDuration: 160 }
    );
    assert.equal(parsed.actions.length, 1);

    const res = applyChatActions(segments, parsed.actions, { totalDuration: 160, sentences });
    assert.equal(res.ok, true);
    if (!res.ok) return;

    assert.equal(res.segments.length, 5);
    assert.equal(res.segments[1].topic, "Cài đặt Node.js");
    assert.equal(res.segments[1].start, 30);
    assert.equal(res.segments[1].end, 50);
    assert.equal(res.segments[2].topic, "Cấu hình biến môi trường");
    assert.equal(res.segments[2].start, 50);
    assert.equal(res.segments[2].end, 70);
    assert.deepEqual(
      res.segments.map((s) => s.topic_no),
      [1, 2, 3, 4, 5]
    );

    const badSplit = parseChatActionsResponse(
      'Tách sát mép\n```autocut-actions\n[{"type":"split_segment","segmentIndex":2,"splitTime":30.5}]\n```',
      segments,
      { totalDuration: 160 }
    );
    assert.equal(badSplit.actions.length, 0);
    assert.equal(badSplit.rejectedReasons.length, 1);
  });

  it("deduplicates twin adjust_boundary actions on the same shared boundary so confirm never fails", () => {
    const segments = makeSegments();
    // LLM returns BOTH #2.end=68 and #3.start=68 for the shared boundary between #2 and #3
    const rawReply = [
      "Mình sẽ dời ranh giới giữa #2 và #3 về 01:08.",
      "```autocut-actions",
      JSON.stringify([
        { type: "adjust_boundary", segmentIndex: 2, edge: "end", newTime: 68, syncNeighbor: true },
        { type: "adjust_boundary", segmentIndex: 3, edge: "start", newTime: 68, syncNeighbor: true },
      ]),
      "```",
    ].join("\n");

    const parsed = parseChatActionsResponse(rawReply, segments, { totalDuration: 160 });
    assert.equal(parsed.actions.length, 1, "Redundant twin boundary action should be deduplicated");

    const res = applyChatActions(segments, parsed.actions, {
      totalDuration: 160,
      sentences: makeSentences(),
    });
    assert.equal(res.ok, true);
    if (!res.ok) return;
    assert.equal(res.segments[1].end, 68);
    assert.equal(res.segments[2].start, 68);

    // Even if two twin actions are passed directly to applyChatActions, the already-synced twin must not fail the batch
    const directRes = applyChatActions(
      segments,
      [
        { type: "adjust_boundary", segmentId: "seg_2", segmentIndex: 2, edge: "end", newTime: 68, syncNeighbor: true },
        { type: "adjust_boundary", segmentId: "seg_3", segmentIndex: 3, edge: "start", newTime: 68, syncNeighbor: true },
      ],
      { totalDuration: 160, sentences: makeSentences() }
    );
    assert.equal(directRes.ok, true);
    if (!directRes.ok) return;
    assert.equal(directRes.segments[1].end, 68);
    assert.equal(directRes.segments[2].start, 68);
  });

  it("shouldRequireConfirmation ALWAYS requires confirmation for any segment-editing action, never auto-applying", () => {
    // Updated spec per user request: ALL segment-editing requests (merge, split, adjust_boundary, rename, delete)
    // MUST require explicit user confirmation before modifying segments on the timeline.
    const segments = makeSegments();

    // No mutating actions (Q&A / seek-only) -> does not require confirmation
    assert.equal(shouldRequireConfirmation([], "tóm tắt video giúp tôi", false), false);

    // Every single mutating action type MUST return true even if LLM sets confirm:false
    const cases = [
      {
        label: "adjust_boundary",
        query: "chỉnh phân đoạn 3 bắt đầu từ 1p08",
        json: '[{"type":"adjust_boundary","segmentIndex":3,"edge":"start","newTime":68,"confirm":false}]',
      },
      {
        label: "merge_segments",
        query: "gộp phân đoạn 1 và 2",
        json: '[{"type":"merge_segments","fromIndex":1,"toIndex":2,"newTopic":"Mở đầu và cài đặt","confirm":false}]',
      },
      {
        label: "split_segment",
        query: "tách phân đoạn 2 tại 00:50",
        json: '[{"type":"split_segment","segmentIndex":2,"splitTime":50,"confirm":false}]',
      },
      {
        label: "rename_segment",
        query: "đổi tên đoạn 1 thành Giới thiệu",
        json: '[{"type":"rename_segment","segmentIndex":1,"newTopic":"Giới thiệu","confirm":false}]',
      },
      {
        label: "delete_segment",
        query: "xóa phân đoạn 4 ngay",
        json: '[{"type":"delete_segment","segmentIndex":4,"confirm":false}]',
      },
    ];

    for (const c of cases) {
      const parsed = parseChatActionsResponse(`Đề xuất\n\`\`\`autocut-actions\n${c.json}\n\`\`\``, segments, {
        totalDuration: 160,
      });
      assert.equal(parsed.actions.length, 1, `Expected 1 action for ${c.label}`);
      assert.equal(
        shouldRequireConfirmation(parsed.actions, c.query, parsed.llmRequestedConfirm),
        true,
        `${c.label} MUST require user confirmation before editing timeline`
      );
    }
  });

  it("rename_segment updates topic, slug, and parts file; delete_segment prevents deleting the last segment", () => {
    const segments = makeSegments();
    const renameParsed = parseChatActionsResponse(
      'Đổi tên\n```autocut-actions\n[{"type":"rename_segment","segmentIndex":1,"newTopic":"Tổng quan AutoCut"}]\n```',
      segments
    );
    const renameRes = applyChatActions(segments, renameParsed.actions, { totalDuration: 160 });
    assert.equal(renameRes.ok, true);
    if (!renameRes.ok) return;
    assert.equal(renameRes.segments[0].topic, "Tổng quan AutoCut");
    assert.equal(renameRes.segments[0].slug, "tong-quan-autocut");
    assert.match(renameRes.segments[0].parts[0].file, /tong-quan-autocut\.mp4$/);

    const deleteParsed = parseChatActionsResponse(
      'Xóa đoạn 4\n```autocut-actions\n[{"type":"delete_segment","segmentIndex":4}]\n```',
      segments
    );
    const deleteRes = applyChatActions(segments, deleteParsed.actions, { totalDuration: 160 });
    assert.equal(deleteRes.ok, true);
    if (!deleteRes.ok) return;
    assert.equal(deleteRes.segments.length, 3);
    assert.equal(deleteRes.primaryActionType, "delete");

    const deleteLast = parseChatActionsResponse(
      'Xóa đoạn duy nhất\n```autocut-actions\n[{"type":"delete_segment","segmentIndex":1}]\n```',
      [segments[0]]
    );
    assert.equal(deleteLast.actions.length, 0);
    assert.match(deleteLast.rejectedReasons[0], /duy nhất|ít nhất 1/i);
  });
});

describe("describeChatAction & selectRelevantTranscript & buildChatSystemPrompt", () => {
  it("describeChatAction builds clear Before -> After preview strings", () => {
    const segments = makeSegments();
    const parsed = parseChatActionsResponse(
      'Gộp\n```autocut-actions\n[{"type":"merge_segments","fromIndex":2,"toIndex":3,"newTopic":"Cài đặt & Chạy thử"}]\n```',
      segments
    );
    const preview = describeChatAction(parsed.actions[0], segments);
    assert.match(preview.title, /Gộp phân đoạn/i);
    assert.match(preview.before, /#2.*#3/);
    assert.match(preview.after, /00:30.*02:00/);
  });

  it("selectRelevantTranscript prioritizes mentioned segment and diacritic-insensitive keywords beyond first 15 lines", () => {
    const segments = makeSegments();
    const manySentences = Array.from({ length: 40 }, (_, i) => ({
      id: `S${String(i + 1).padStart(4, "0")}`,
      start: i * 4,
      end: i * 4 + 3.5,
      text:
        i === 32
          ? "Phần này giải thích chi tiết về lập trình hàm nâng cao."
          : `Câu thoại số ${i + 1} trong bài giảng.`,
    }));

    // Mention #4 (120..160s -> indices 30..39)
    const bySegment = selectRelevantTranscript(manySentences, segments, "Tóm tắt giúp mình phân đoạn 4", undefined, 10);
    assert.ok(bySegment.some((s) => s.id === "S0033"), "Should include sentence inside segment #4");

    // Keyword without Vietnamese diacritics
    const byKeyword = selectRelevantTranscript(manySentences, segments, "đoạn nào nói về lap trinh ham?", undefined, 10);
    assert.ok(byKeyword.some((s) => s.id === "S0033"), "Should match Vietnamese text diacritic-insensitively");

    // Broad summary should sample across the timeline (not just S0001..S0010)
    const summary = selectRelevantTranscript(manySentences, segments, "Tóm tắt toàn bộ video", undefined, 10);
    assert.equal(summary.length, 10);
    assert.ok(summary.some((s) => s.start >= 100), "Summary sampling should cover late sentences too");

    // Merging 2 segments where #1 alone has >=8 sentences must balance transcript across BOTH #1 and #2
    const denseSentences = Array.from({ length: 24 }, (_, i) => ({
      id: `D${String(i + 1).padStart(4, "0")}`,
      start: i * 3,
      end: i * 3 + 2.5,
      text: i < 10 ? `Nội dung mở đầu câu ${i + 1}` : `Nội dung cài đặt câu ${i + 1}`,
    }));
    const forMerge = selectRelevantTranscript(denseSentences, segments, "gộp đoạn 1 và đoạn 2", undefined, 8);
    assert.ok(
      forMerge.some((s) => s.start < 30),
      "Balanced merge transcript must include sentences from segment #1"
    );
    assert.ok(
      forMerge.some((s) => s.start >= 30 && s.start < 70),
      "Balanced merge transcript must include sentences from segment #2"
    );
  });

  it("buildChatSystemPrompt instructs native timeline_actions tool, concise solution summary, and forbids leaking raw JSON", () => {
    // Updated spec: migrated from markdown ```autocut-actions``` prompting to native Groq/OpenAI `timeline_actions` tool
    // to eliminate HTTP 400 tool_use_failed on openai/gpt-oss-20b and guarantee raw JSON is never shown to users.
    const prompt = buildChatSystemPrompt(
      {
        videoTitle: "Bai01.mp4",
        lesson: "Bài 01",
        totalDuration: 160,
        currentTime: 45,
        activeSegmentId: "seg_2",
        segments: makeSegments(),
        transcript: makeSentences(),
      },
      "Gộp phân đoạn 2 và 3"
    );

    assert.match(prompt, /timeline_actions/);
    assert.match(prompt, /xác nhận/i);
    assert.match(prompt, /hướng giải quyết/i);
    assert.match(prompt, /KHÔNG BAO GIỜ.*JSON|autocut-actions/i);
    assert.match(prompt, /#2 \[30\.0s -> 70\.0s\]/);
    assert.match(prompt, /Playhead hiện tại: 45\.0s/);
    assert.match(prompt, /ĐẶT TÊN KHI GỘP/i);
    assert.match(prompt, /deltaSeconds:\s*\+?1/i);
    assert.match(prompt, /deltaSeconds:\s*-3/i);
  });

  it("buildChatSystemPrompt uses a compact transcript budget for direct timeline edit commands to stay under Groq TPM", () => {
    const segments = makeSegments();
    const manySentences = Array.from({ length: 40 }, (_, i) => ({
      id: `S${String(i + 1).padStart(4, "0")}`,
      start: i * 4,
      end: i * 4 + 3.5,
      text: `Câu thoại số ${i + 1} khá dài để kiểm tra ngân sách token prompt.`,
    }));
    const editPrompt = buildChatSystemPrompt(
      { videoTitle: "Bai01.mp4", totalDuration: 160, segments, transcript: manySentences },
      "chỉnh phân đoạn 3 bắt đầu từ 1p08"
    );
    const match = editPrompt.match(/\((\d+)\/40 câu thoại\)/);
    assert.ok(match, "Expected transcript count summary in prompt");
    assert.ok(
      Number(match[1]) <= 8,
      `Timeline edit commands should send <= 8 transcript sentences to save Groq TPM, got ${match[1]}`
    );
  });

  it("chat route, chat panel, and page.tsx wire propose-confirm-execute flow without hardcoded #2 & #3 button", () => {
    const routeSrc = fs.readFileSync(path.join(FRONTEND_ROOT, "src/app/api/chat/route.ts"), "utf-8");
    const panelSrc = fs.readFileSync(
      path.join(FRONTEND_ROOT, "src/components/AiAssistantChatPanel.tsx"),
      "utf-8"
    );
    const pageSrc = fs.readFileSync(path.join(FRONTEND_ROOT, "src/app/page.tsx"), "utf-8");

    assert.match(routeSrc, /buildChatSystemPrompt/);
    assert.match(routeSrc, /parseGroqChatMessage/);
    assert.match(routeSrc, /userQuery:\s*latestUserQuery/);
    assert.match(routeSrc, /TIMELINE_ACTIONS_TOOL/);
    assert.match(routeSrc, /tool_choice:\s*"auto"/);
    assert.match(routeSrc, /shouldRequireConfirmation/);
    assert.match(routeSrc, /messages\.slice\(-6\)/);
    assert.doesNotMatch(routeSrc, /parsed\.cleanReply \|\| reply/);
    assert.doesNotMatch(routeSrc, /transcript\.slice\(0,\s*15\)/);
    assert.doesNotMatch(routeSrc, /generativelanguage\.googleapis\.com|api\.openai\.com|api\.anthropic\.com/);

    assert.doesNotMatch(panelSrc, /Xác nhận gộp #2 & #3/);
    assert.doesNotMatch(panelSrc, /AI_MODELS|selectedModel|isModelDropdownOpen|Chọn mô hình AI/);
    assert.match(panelSrc, /applyChatActions/);
    assert.match(panelSrc, /classifyConfirmationIntent/);
    assert.match(panelSrc, /Xác nhận thực hiện/);
    // Updated spec: frontend must never auto-apply proposed segment edits before explicit user confirmation
    assert.doesNotMatch(panelSrc, /if\s*\(\s*proposedActions\.length\s*>\s*0\s*&&\s*!requiresConfirmation\s*\)/);

    assert.match(pageSrc, /onApplySegments=\{handleApplyChatSegments\}/);
    assert.match(pageSrc, /onUndo=\{handleUndo\}/);
    assert.match(pageSrc, /onSeek=\{handleSeek\}/);
  });
});
