import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import {
  TIMELINE_ACTIONS_TOOL,
  applyChatActions,
  buildChatSystemPrompt,
  buildSegmentsFingerprint,
  canUndoAppliedProposal,
  classifyConfirmationIntent,
  describeChatAction,
  parseChatActionsResponse,
  parseGroqChatMessage,
  resolveProposalPreviews,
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

  it("flags malformed/truncated tool_calls and unclosed json action fences instead of silently swallowing them", () => {
    const segments = makeSegments();

    // 1. Truncated JSON inside tool_calls (e.g. hit max_tokens mid-tool call) alongside prose promise
    const truncatedToolMsg = {
      content: "Mình sẽ gộp phân đoạn #1 và #2 thành một đoạn nhé.",
      tool_calls: [
        {
          id: "call_trunc_1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: '{"summary":"Gộp đoạn 1 và 2","confirm":true,"actions":[{"type":"merge_segments","fromIndex":1',
          },
        },
      ],
    };
    const parsedTrunc = parseGroqChatMessage(truncatedToolMsg, segments, { totalDuration: 160 });
    assert.equal(parsedTrunc.actions.length, 0);
    assert.equal(parsedTrunc.hasMalformedToolCall, true);

    // 2. Empty tool_calls arguments string must also be flagged as malformed
    const emptyArgsMsg = {
      content: "Mình đang thực hiện thao tác.",
      tool_calls: [
        {
          id: "call_empty_1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: "   ",
          },
        },
      ],
    };
    const parsedEmpty = parseGroqChatMessage(emptyArgsMsg, segments, { totalDuration: 160 });
    assert.equal(parsedEmpty.hasMalformedToolCall, true);

    // 3. Valid tool call must have hasMalformedToolCall === false
    const validToolMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_ok_1",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Gộp đoạn #1 và #2. Bạn xác nhận không?",
              confirm: true,
              actions: [{ type: "merge_segments", fromIndex: 1, toIndex: 2, newTopic: "Mở đầu và cài đặt" }],
            }),
          },
        },
      ],
    };
    const parsedValid = parseGroqChatMessage(validToolMsg, segments, { totalDuration: 160 });
    assert.equal(parsedValid.hasMalformedToolCall, false);
    assert.equal(parsedValid.actions.length, 1);

    // 4. Unclosed ```json action block in content must flag hasUnclosedActionBlock
    const unclosedJsonAction = parseGroqChatMessage(
      {
        content: 'Mình sẽ dời mốc #2.\n```json\n[{"type":"adjust_boundary","segmentIndex":2,"edge":"end"',
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(unclosedJsonAction.hasUnclosedActionBlock, true);

    // 5. Closed ```autocut-actions``` block with malformed JSON must ALSO flag hasMalformedToolCall so route.ts falls back
    const malformedClosedBlock = parseGroqChatMessage(
      {
        content: "Mình sẽ gộp đoạn 1 và 2 nhé.\n```autocut-actions\n{not valid json\n```",
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(malformedClosedBlock.actions.length, 0);
    assert.equal(malformedClosedBlock.hasMalformedToolCall, true);

    // 6. Valid JSON in tool_calls but invalid action type / unknown tool name / confirm:true with empty actions
    // must ALL flag hasMalformedToolCall so model never promises without showing a card
    const unknownActionType = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_bad_type",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Mình sẽ gộp đoạn 1 và 2 nhé?",
                confirm: true,
                actions: [{ type: "merge", fromIndex: 1, toIndex: 2 }],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(unknownActionType.actions.length, 0);
    assert.equal(unknownActionType.hasMalformedToolCall, true);

    const unknownToolName = parseGroqChatMessage(
      {
        content: "Mình sẽ xóa đoạn 4 nhé.",
        tool_calls: [
          {
            id: "call_bad_fn",
            type: "function",
            function: {
              name: "remove_clip",
              arguments: JSON.stringify({ segmentIndex: 4 }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(unknownToolName.actions.length, 0);
    assert.equal(unknownToolName.hasMalformedToolCall, true);

    const emptyConfirmActions = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_empty_actions",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Mình sẽ gộp đoạn 1 và 2 nhé?",
                confirm: true,
                actions: [],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(emptyConfirmActions.actions.length, 0);
    assert.equal(emptyConfirmActions.hasMalformedToolCall, true);
  });

  it("preserves syncNeighbor=false when deduplicating identical same-segment adjust_boundary actions", () => {
    const segments = makeSegments();

    // Duplicate on SAME segment & SAME edge with syncNeighbor: false must keep syncNeighbor: false
    const dupSameEdge = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_same_edge",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Cắt bỏ 5s đầu đoạn #2 mà không kéo đoạn #1. Bạn xác nhận không?",
                confirm: true,
                actions: [
                  { type: "adjust_boundary", segmentIndex: 2, edge: "start", deltaSeconds: 5, syncNeighbor: false },
                  { type: "adjust_boundary", segmentIndex: 2, edge: "start", newTime: 35, syncNeighbor: false },
                ],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(dupSameEdge.actions.length, 1);
    assert.equal(dupSameEdge.actions[0].type, "adjust_boundary");
    if (dupSameEdge.actions[0].type === "adjust_boundary") {
      assert.equal(dupSameEdge.actions[0].syncNeighbor, false);
    }

    // Twin pair across contiguous neighbor boundary (#2.end + #3.start) SHOULD enable syncNeighbor: true
    const twinPair = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_twin_pair",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Dời ranh giới chung giữa #2 và #3 về 01:08. Bạn xác nhận không?",
                confirm: true,
                actions: [
                  { type: "adjust_boundary", segmentIndex: 2, edge: "end", newTime: 68, syncNeighbor: false },
                  { type: "adjust_boundary", segmentIndex: 3, edge: "start", newTime: 68, syncNeighbor: false },
                ],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(twinPair.actions.length, 1);
    if (twinPair.actions[0].type === "adjust_boundary") {
      assert.equal(twinPair.actions[0].syncNeighbor, true);
    }
  });

  it("enforces joinedVideos boundaries even when segments omit videoIndex and clamps adjust_boundary inside its source video", () => {
    const joinedVideos = [
      { startOffset: 0, endOffset: 70 },
      { startOffset: 70, endOffset: 160 },
    ];
    // Segments WITHOUT explicit videoIndex field: #1(0..30), #2(30..70) in video 1; #3(70..120), #4(120..160) in video 2
    const segmentsWithoutVideoIndex = makeSegments().map(({ id, topic, start, end }) => ({
      id,
      topic,
      start,
      end,
    }));

    // 1. Cross-video merge (#2 and #3) must be rejected using joinedVideos offsets
    const crossMerge = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_cross_merge",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Gộp #2 và #3",
                confirm: true,
                actions: [{ type: "merge_segments", fromIndex: 2, toIndex: 3 }],
              }),
            },
          },
        ],
      },
      segmentsWithoutVideoIndex,
      { totalDuration: 160, joinedVideos }
    );
    assert.equal(crossMerge.actions.length, 0);
    assert.match(crossMerge.rejectedReasons[0] || "", /hai video khác nhau/i);

    // 2. Extending #2.end beyond video 1's endOffset (70s -> 85s) when gap exists at start of video 2 must be rejected
    const withVideo2Gap = [
      { id: "seg_1", topic: "Video 1 - Mở đầu", start: 0, end: 30 },
      { id: "seg_2", topic: "Video 1 - Cuối", start: 30, end: 70 },
      { id: "seg_4", topic: "Video 2 - Sau khi xóa đoạn đầu", start: 100, end: 160 },
    ];
    const overflowClip = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_overflow_clip",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Kéo dài #2 đến 85s",
                confirm: true,
                actions: [{ type: "adjust_boundary", segmentIndex: 2, edge: "end", newTime: 85, syncNeighbor: false }],
              }),
            },
          },
        ],
      },
      withVideo2Gap,
      { totalDuration: 160, joinedVideos }
    );
    assert.equal(overflowClip.actions.length, 0);
    assert.match(overflowClip.rejectedReasons[0] || "", /phạm vi video/i);
  });

  it("validates multi-action batches sequentially so conflicting follow-up actions are rejected before confirmation", () => {
    const segments = makeSegments();

    // 1. [merge(#1,#2), delete(#2)]: seg_2 disappears after merge, so delete(#2) must be filtered out on parse
    const conflictBatch = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_seq_1",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Gộp #1 và #2 rồi xóa #2.",
                confirm: true,
                actions: [
                  { type: "merge_segments", fromIndex: 1, toIndex: 2, newTopic: "Mở đầu và cài đặt" },
                  { type: "delete_segment", segmentIndex: 2 },
                ],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(conflictBatch.actions.length, 1);
    assert.equal(conflictBatch.actions[0].type, "merge_segments");
    assert.equal(conflictBatch.rejectedReasons.length, 1);
    assert.equal(applyChatActions(segments, conflictBatch.actions, { totalDuration: 160 }).ok, true);

    // 2. [delete(#1), delete(#2)] on a 2-segment timeline: 2nd delete would leave 0 segments -> rejected at parse time
    const twoSegs = segments.slice(0, 2);
    const deleteAllBatch = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_seq_2",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Xóa cả #1 và #2.",
                confirm: true,
                actions: [
                  { type: "delete_segment", segmentIndex: 1 },
                  { type: "delete_segment", segmentIndex: 2 },
                ],
              }),
            },
          },
        ],
      },
      twoSegs,
      { totalDuration: 70 }
    );
    assert.equal(deleteAllBatch.actions.length, 1);
    assert.equal(deleteAllBatch.rejectedReasons.length, 1);
    const appliedTwo = applyChatActions(twoSegs, deleteAllBatch.actions, { totalDuration: 70 });
    assert.equal(appliedTwo.ok, true);
    if (appliedTwo.ok) {
      assert.equal(appliedTwo.segments.length, 1);
    }

    // 3. Valid independent multi-action batch [merge(#1,#2), delete(#4)] MUST keep both actions and succeed on apply
    const validBatch = parseGroqChatMessage(
      {
        content: null,
        tool_calls: [
          {
            id: "call_seq_3",
            type: "function",
            function: {
              name: "timeline_actions",
              arguments: JSON.stringify({
                summary: "Gộp #1 và #2 đồng thời xóa #4.",
                confirm: true,
                actions: [
                  { type: "merge_segments", fromIndex: 1, toIndex: 2, newTopic: "Mở đầu và cài đặt" },
                  { type: "delete_segment", segmentIndex: 4 },
                ],
              }),
            },
          },
        ],
      },
      segments,
      { totalDuration: 160 }
    );
    assert.equal(validBatch.actions.length, 2);
    assert.equal(validBatch.rejectedReasons.length, 0);
    const appliedValid = applyChatActions(segments, validBatch.actions, { totalDuration: 160 });
    assert.equal(appliedValid.ok, true);
    if (appliedValid.ok) {
      assert.equal(appliedValid.segments.length, 2);
    }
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

    // Case 5 (Phase 3 #12): Extending START of segment #5 ("kéo dài đầu phân đoạn 5 thêm 3 giây")
    // Correct sign is -3 (start 351.2 -> 348.2). If LLM mistakenly outputs +3, guard must invert to -3.
    const extendStartMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_ext_start",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Kéo dài đầu phân đoạn 5 thêm 3 giây.",
              confirm: true,
              actions: [
                { type: "adjust_boundary", segmentIndex: 5, edge: "start", deltaSeconds: 3, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const resExtStart = parseGroqChatMessage(extendStartMsg, segments, {
      totalDuration: 442.6,
      userQuery: "kéo dài đầu phân đoạn 5 thêm 3 giây",
    });
    assert.equal(resExtStart.actions.length, 1);
    if (resExtStart.actions[0].type === "adjust_boundary") {
      assert.equal(resExtStart.actions[0].deltaSeconds, -3);
    }

    // Case 6 (Phase 3 #12): Adding time to END of segment #4 ("thêm 2 giây vào cuối đoạn 4")
    // Correct sign is +2 (end 351.2 -> 353.2). If LLM mistakenly outputs -2, guard must invert to +2.
    const extendEndMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_ext_end",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Thêm 2 giây vào cuối đoạn 4.",
              confirm: true,
              actions: [
                { type: "adjust_boundary", segmentIndex: 4, edge: "end", deltaSeconds: -2, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const resExtEnd = parseGroqChatMessage(extendEndMsg, segments, {
      totalDuration: 442.6,
      userQuery: "thêm 2 giây vào cuối đoạn 4",
    });
    assert.equal(resExtEnd.actions.length, 1);
    if (resExtEnd.actions[0].type === "adjust_boundary") {
      assert.equal(resExtEnd.actions[0].deltaSeconds, 2);
    }

    // Case 7 (Phase 3 #12): Vietnamese number words > 10 ("mười lăm giây", "hai mươi giây")
    const vnWordOverTenMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_vn_15",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Cắt 15 giây đầu phân đoạn 5.",
              confirm: true,
              actions: [
                { type: "adjust_boundary", segmentIndex: 5, edge: "start", deltaSeconds: -15, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const resVn15 = parseGroqChatMessage(vnWordOverTenMsg, segments, {
      totalDuration: 442.6,
      userQuery: "cắt mười lăm giây đầu phân đoạn 5 ghép vào cuối phân đoạn 4",
    });
    assert.equal(resVn15.actions.length, 1);
    if (resVn15.actions[0].type === "adjust_boundary") {
      assert.equal(resVn15.actions[0].deltaSeconds, 15);
    }

    // Case 8 (Phase 3 #12): Ambiguous extend without đầu/cuối ("kéo dài phân đoạn 4 thêm 2 giây") -> do NOT override
    const ambiguousExtendMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_ambig",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Kéo dài cuối phân đoạn 4 thêm 2 giây.",
              confirm: true,
              actions: [
                { type: "adjust_boundary", segmentIndex: 4, edge: "end", deltaSeconds: 2, syncNeighbor: true },
              ],
            }),
          },
        },
      ],
    };
    const resAmbig = parseGroqChatMessage(ambiguousExtendMsg, segments, {
      totalDuration: 442.6,
      userQuery: "kéo dài phân đoạn 4 thêm 2 giây",
    });
    assert.equal(resAmbig.actions.length, 1);
    if (resAmbig.actions[0].type === "adjust_boundary") {
      assert.equal(resAmbig.actions[0].deltaSeconds, 2);
    }

    // Case 9: Extending into contiguous neighbor with LLM mistakenly setting syncNeighbor:false
    // MUST enable syncNeighbor:true unless user explicitly forbade touching neighbor
    const extendNoSyncMsg = {
      content: null,
      tool_calls: [
        {
          id: "call_ext_nosync",
          type: "function",
          function: {
            name: "timeline_actions",
            arguments: JSON.stringify({
              summary: "Kéo dài đầu phân đoạn 5 thêm 3 giây.",
              confirm: true,
              actions: [
                { type: "adjust_boundary", segmentIndex: 5, edge: "start", deltaSeconds: -3, syncNeighbor: false },
              ],
            }),
          },
        },
      ],
    };
    const resExtAutoSync = parseGroqChatMessage(extendNoSyncMsg, segments, {
      totalDuration: 442.6,
      userQuery: "kéo dài đầu phân đoạn 5 thêm 3 giây",
    });
    assert.equal(resExtAutoSync.actions.length, 1, "Extend into contiguous neighbor must auto-sync instead of rejecting as overlap");
    if (resExtAutoSync.actions[0].type === "adjust_boundary") {
      assert.equal(resExtAutoSync.actions[0].deltaSeconds, -3);
      assert.equal(resExtAutoSync.actions[0].syncNeighbor, true);
    }

    // Explicit opt-out ("không kéo đoạn 4") must respect syncNeighbor:false (and thus reject overlap)
    const resExtForbidSync = parseGroqChatMessage(extendNoSyncMsg, segments, {
      totalDuration: 442.6,
      userQuery: "kéo dài đầu phân đoạn 5 thêm 3 giây nhưng không kéo đoạn 4",
    });
    assert.equal(resExtForbidSync.actions.length, 0);
    assert.match(resExtForbidSync.rejectedReasons[0] || "", /chồng lấn/i);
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
  it("recognizes short and natural Vietnamese/English confirmations with polite particles", () => {
    for (const phrase of [
      "ok",
      "OK!",
      "Đồng ý",
      "xác nhận.",
      "áp dụng",
      "làm đi",
      "chốt",
      "yes",
      "confirm",
      "ok bạn",
      "ok nhé",
      "ừ làm đi",
      "ừm đồng ý nhé",
      "đồng ý nha",
      "áp dụng giúp mình nhé",
      "chốt luôn đi",
      "dạ làm đi ạ",
      "vâng xác nhận giúp tôi",
      "yes please",
      "đúng nhé",
      "đúng ạ",
      "dạ ạ",
      "ừ đúng rồi bạn",
    ]) {
      assert.equal(classifyConfirmationIntent(phrase), "confirm", `Expected confirm for "${phrase}"`);
    }
  });

  it("recognizes short and natural cancellations with polite particles", () => {
    for (const phrase of [
      "hủy",
      "huỷ!",
      "không",
      "thôi",
      "bỏ qua",
      "cancel",
      "no",
      "hủy nhé",
      "hủy giúp mình",
      "thôi bỏ đi",
      "thôi không cần đâu",
      "không cần đâu bạn",
      "không đồng ý",
      "không đồng ý nhé",
      "đừng làm nữa",
      "giữ nguyên đi",
      "no thanks",
      "dừng nhé",
      "bỏ nhé",
      "bỏ nha",
      "thôi bỏ nhé",
    ]) {
      assert.equal(classifyConfirmationIntent(phrase), "cancel", `Expected cancel for "${phrase}"`);
    }
  });

  it("returns other when user gives modified instructions, conditions, or asks follow-up questions", () => {
    for (const phrase of [
      "ok nhưng đổi tên thành Mở đầu nhé",
      "ừ nhưng lùi 2 giây thôi",
      "không, gộp đoạn 1 và 2 đi",
      "tại sao lại gộp hai đoạn này?",
      "lùi 2 giây thôi",
      "hủy đoạn 2 đi",
      "thôi xóa đoạn 3 giúp mình",
      "ok gộp thêm đoạn 4 nhé",
      "đồng ý không?",
      "xác nhận lại xem đoạn 3 nói gì?",
      "dung nhe",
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

  it("preserves single part without splitting into _Phan1/_Phan2 when merging, renaming, or adjusting >7min segments", () => {
    const longSegments = [
      {
        id: "long_1",
        section_no: 1,
        section: "01_NoiDung",
        topic_no: 1,
        topic: "Phần lý thuyết 1",
        slug: "phan-ly-thuyet-1",
        start_id: "S0001",
        end_id: "S0050",
        start: 0,
        end: 250,
        parts: [{ part: 1, start: 0, end: 250, file: "01_NoiDung/01_phan-ly-thuyet-1.mp4" }],
      },
      {
        id: "long_2",
        section_no: 1,
        section: "01_NoiDung",
        topic_no: 2,
        topic: "Phần lý thuyết 2",
        slug: "phan-ly-thuyet-2",
        start_id: "S0051",
        end_id: "S0100",
        start: 250,
        end: 500,
        parts: [{ part: 1, start: 250, end: 500, file: "01_NoiDung/02_phan-ly-thuyet-2.mp4" }],
      },
      {
        id: "long_3",
        section_no: 2,
        section: "02_ThucHanh",
        topic_no: 3,
        topic: "Thực hành nhanh",
        slug: "thuc-hanh-nhanh",
        start_id: "S0101",
        end_id: "S0120",
        start: 500,
        end: 560,
        parts: [{ part: 1, start: 500, end: 560, file: "02_ThucHanh/03_thuc-hanh-nhanh.mp4" }],
      },
    ];

    // 1. Merge #1 + #2 (500s > 420s) WITH newTopic must stay 1 single part
    const mergeRes = applyChatActions(
      longSegments,
      [{ type: "merge_segments", segmentIds: ["long_1", "long_2"], fromIndex: 1, toIndex: 2, newTopic: "Tổng hợp lý thuyết nền tảng" }],
      { totalDuration: 560 }
    );
    assert.equal(mergeRes.ok, true);
    if (!mergeRes.ok) return;
    assert.equal(mergeRes.segments[0].parts.length, 1, "Merged >420s clip with newTopic must keep 1 single part");
    assert.equal(mergeRes.segments[0].parts[0].start, 0);
    assert.equal(mergeRes.segments[0].parts[0].end, 500);
    assert.equal(mergeRes.segments[0].parts[0].file.includes("_Phan"), false);
    assert.match(mergeRes.segments[0].parts[0].file, /tong-hop-ly-thuyet-nen-tang\.mp4$/);

    // 2. Rename that merged 500s segment must still stay 1 single part
    const renameRes = applyChatActions(
      mergeRes.segments,
      [{ type: "rename_segment", segmentId: "long_1", segmentIndex: 1, newTopic: "Toàn bộ lý thuyết" }],
      { totalDuration: 560 }
    );
    assert.equal(renameRes.ok, true);
    if (!renameRes.ok) return;
    assert.equal(renameRes.segments[0].parts.length, 1, "Renaming single-part >420s segment must keep 1 single part");
    assert.equal(renameRes.segments[0].parts[0].file.includes("_Phan"), false);

    // 3. Adjust boundary on that 500s segment (500s -> 495s > 420s) must still stay 1 single part
    const adjustRes = applyChatActions(
      renameRes.segments,
      [{ type: "adjust_boundary", segmentId: "long_1", segmentIndex: 1, edge: "end", deltaSeconds: -5, syncNeighbor: true }],
      { totalDuration: 560 }
    );
    assert.equal(adjustRes.ok, true);
    if (!adjustRes.ok) return;
    assert.equal(adjustRes.segments[0].parts.length, 1, "Adjusting single-part >420s segment must keep 1 single part");
    assert.equal(adjustRes.segments[0].parts[0].end, 495);
    assert.equal(adjustRes.segments[0].parts[0].file.includes("_Phan"), false);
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

    // Multi-video prompt must infer [V1]/[V2] tags from joinedVideos even when segments omit videoIndex
    const multiVideoPrompt = buildChatSystemPrompt(
      {
        videoTitle: "Merged.mp4",
        totalDuration: 160,
        segments: makeSegments().map(({ id, topic, start, end }) => ({ id, topic, start, end })),
        joinedVideos: [
          { startOffset: 0, endOffset: 70 },
          { startOffset: 70, endOffset: 160 },
        ],
      },
      "gộp đoạn 2 và 3"
    );
    assert.match(multiVideoPrompt, /#2 \[30\.0s -> 70\.0s\] \(00:30-01:10\) \[V1\]/);
    assert.match(multiVideoPrompt, /#3 \[70\.0s -> 120\.0s\] \(01:10-02:00\) \[V2\]/);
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
      Number(match[1]) <= 6,
      `Timeline edit commands should send <= 6 transcript sentences to stay comfortably under Groq TPM, got ${match[1]}`
    );

    // Phase 4 #13a: combined static tool schema + system prompt overhead must stay compact (< 3800 chars)
    const toolSchemaChars = JSON.stringify(TIMELINE_ACTIONS_TOOL).length;
    const basePromptChars = buildChatSystemPrompt(undefined, "").length;
    assert.ok(
      toolSchemaChars + basePromptChars < 3800,
      `Expected compact base prompt + tool schema (< 3800 chars), got ${toolSchemaChars + basePromptChars}`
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
    assert.match(routeSrc, /joinedVideos:\s*videoContext\?\.joinedVideos/);
    assert.match(routeSrc, /hasMalformedToolCall/);
    assert.match(routeSrc, /CHAT-MALFORMED_TOOL_CALL/);
    assert.match(routeSrc, /AbortSignal\.timeout/);
    assert.match(routeSrc, /verifyChatAuthToken/);
    assert.match(routeSrc, /isValidJwtSecret/);
    assert.match(routeSrc, /sanitizeChatRequestBody/);
    // Updated spec after merging F06 from develop: reuse official F06 checkRateLimit instead of a duplicate limiter
    assert.match(routeSrc, /checkRateLimit/);
    assert.match(routeSrc, /TIMELINE_ACTIONS_TOOL/);
    assert.match(routeSrc, /tool_choice:\s*"auto"/);
    assert.match(routeSrc, /shouldRequireConfirmation/);
    assert.doesNotMatch(routeSrc, /parsed\.cleanReply \|\| reply/);
    assert.doesNotMatch(routeSrc, /transcript\.slice\(0,\s*15\)/);
    assert.doesNotMatch(routeSrc, /generativelanguage\.googleapis\.com|api\.openai\.com|api\.anthropic\.com/);

    assert.doesNotMatch(panelSrc, /Xác nhận gộp #2 & #3/);
    assert.doesNotMatch(panelSrc, /AI_MODELS|selectedModel|isModelDropdownOpen|Chọn mô hình AI/);
    assert.match(panelSrc, /apiFetch\("\/api\/chat"/);
    // Guard against 429 post-await race condition when switching videos (wired through F06 readRateLimitError)
    assert.match(
      panelSrc,
      /readRateLimitError\(resp\)[\s\S]*?requestEpoch !== sessionEpochRef\.current/
    );
    assert.match(panelSrc, /applyChatActions/);
    assert.match(panelSrc, /classifyConfirmationIntent/);
    assert.match(panelSrc, /Xác nhận thực hiện/);
    assert.match(panelSrc, /joinedVideos:/);
    // Phase 2 UI safety wiring: AbortController + session epoch (#4), fingerprint-guarded Undo (#9), live pending previews (#10), dynamic welcome sync (#13c)
    assert.match(panelSrc, /abortControllerRef/);
    assert.match(panelSrc, /sessionEpochRef/);
    assert.match(panelSrc, /new AbortController\(\)/);
    assert.match(panelSrc, /signal:\s*controller\.signal/);
    assert.match(panelSrc, /buildSegmentsFingerprint/);
    assert.match(panelSrc, /canUndoAppliedProposal/);
    assert.match(panelSrc, /resolveProposalPreviews/);
    assert.match(panelSrc, /isWelcome/);
    // Pending proposal Confirm & Cancel buttons must be disabled while an AI request is in flight
    assert.match(
      panelSrc,
      /onClick=\{\(\) => handleConfirmProposal\(msg\.id\)\}[\s\S]{0,120}?disabled=\{isLoading\}/
    );
    assert.match(
      panelSrc,
      /onClick=\{\(\) => handleCancelProposal\(msg\.id\)\}[\s\S]{0,120}?disabled=\{isLoading\}/
    );
    // Updated spec: frontend must never auto-apply proposed segment edits before explicit user confirmation
    assert.doesNotMatch(panelSrc, /if\s*\(\s*proposedActions\.length\s*>\s*0\s*&&\s*!requiresConfirmation\s*\)/);
    // Avoid dead-code contract: chat panel consumes server requiresConfirmation alongside safety invariant
    assert.match(panelSrc, /data\.requiresConfirmation/);

    assert.match(pageSrc, /onApplySegments=\{handleApplyChatSegments\}/);
    assert.match(pageSrc, /onUndo=\{handleUndo\}/);
    assert.match(pageSrc, /onSeek=\{handleSeek\}/);
  });

  it("canUndoAppliedProposal disables chat card Undo as soon as manual edits or Ctrl+Z change timeline segments", () => {
    const original = makeSegments();
    const res = applyChatActions(
      original,
      [{ type: "rename_segment", segmentId: "seg_1", segmentIndex: 1, newTopic: "Mở đầu mới" }],
      { totalDuration: 160 }
    );
    assert.equal(res.ok, true);
    if (!res.ok) return;

    const appliedFp = buildSegmentsFingerprint(res.segments);

    // Immediately after apply: matches current timeline -> Undo is safe
    assert.equal(
      canUndoAppliedProposal({
        msgId: "bot_2",
        proposalStatus: "applied",
        appliedSegmentsFingerprint: appliedFp,
        lastAppliedMsgId: "bot_2",
        currentSegmentsFingerprint: buildSegmentsFingerprint(res.segments),
        canUndo: true,
      }),
      true
    );

    // After user manually drags a boundary on timeline -> fingerprint diverges -> Undo on chat card MUST be disabled
    const afterManualDrag = res.segments.map((s, idx) => (idx === 1 ? { ...s, end: 72 } : s));
    assert.equal(
      canUndoAppliedProposal({
        msgId: "bot_2",
        proposalStatus: "applied",
        appliedSegmentsFingerprint: appliedFp,
        lastAppliedMsgId: "bot_2",
        currentSegmentsFingerprint: buildSegmentsFingerprint(afterManualDrag),
        canUndo: true,
      }),
      false
    );

    // After user already pressed Ctrl+Z on timeline (reverted to original) -> Undo on chat card MUST be disabled
    assert.equal(
      canUndoAppliedProposal({
        msgId: "bot_2",
        proposalStatus: "applied",
        appliedSegmentsFingerprint: appliedFp,
        lastAppliedMsgId: "bot_2",
        currentSegmentsFingerprint: buildSegmentsFingerprint(original),
        canUndo: true,
      }),
      false
    );

    // Older applied card (not lastAppliedMsgId) or canUndo=false -> MUST be disabled
    assert.equal(
      canUndoAppliedProposal({
        msgId: "bot_1",
        proposalStatus: "applied",
        appliedSegmentsFingerprint: appliedFp,
        lastAppliedMsgId: "bot_2",
        currentSegmentsFingerprint: appliedFp,
        canUndo: true,
      }),
      false
    );
    assert.equal(
      canUndoAppliedProposal({
        msgId: "bot_2",
        proposalStatus: "applied",
        appliedSegmentsFingerprint: appliedFp,
        lastAppliedMsgId: "bot_2",
        currentSegmentsFingerprint: appliedFp,
        canUndo: false,
      }),
      false
    );
  });

  it("resolveProposalPreviews computes live previews while pending and keeps frozen snapshot after applied/cancelled", () => {
    const initialSegments = makeSegments();
    const actions = [
      {
        type: "adjust_boundary",
        segmentId: "seg_2",
        segmentIndex: 2,
        edge: "end",
        deltaSeconds: -2,
        syncNeighbor: true,
      },
    ];
    const initialSnapshot = actions.map((act) => describeChatAction(act, initialSegments));
    assert.match(initialSnapshot[0].before, /01:10/);
    assert.match(initialSnapshot[0].after, /01:08/);

    // User manually drags #2.end from 70s -> 75s while proposal is still pending
    const manuallyEdited = initialSegments.map((s) =>
      s.id === "seg_2" ? { ...s, end: 75 } : s.id === "seg_3" ? { ...s, start: 75 } : s
    );
    const livePending = resolveProposalPreviews(actions, manuallyEdited, "pending", initialSnapshot);
    assert.match(livePending[0].before, /01:15/, "Pending preview must reflect latest timeline segment bounds");
    assert.match(livePending[0].after, /01:13/, "Pending preview deltaSeconds must compute from latest edge");

    // If user manually deleted #2 while pending -> live preview must warn segment no longer exists
    const afterDelete = initialSegments.filter((s) => s.id !== "seg_2");
    const liveDeleted = resolveProposalPreviews(actions, afterDelete, "pending", initialSnapshot);
    assert.match(liveDeleted[0].before, /không còn tồn tại/i);

    // Once applied, preview MUST stay frozen to the execution snapshot even after segments change
    const appliedSnapshot = actions.map((act) => describeChatAction(act, manuallyEdited));
    const afterApplySegments = manuallyEdited.map((s) =>
      s.id === "seg_2" ? { ...s, end: 73 } : s.id === "seg_3" ? { ...s, start: 73 } : s
    );
    const frozenAfterApply = resolveProposalPreviews(
      actions,
      afterApplySegments,
      "applied",
      appliedSnapshot
    );
    assert.match(frozenAfterApply[0].before, /01:15/);
    assert.match(frozenAfterApply[0].after, /01:13/);
  });
});
