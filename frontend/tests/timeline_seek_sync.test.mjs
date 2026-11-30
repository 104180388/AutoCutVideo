import assert from "node:assert/strict";
import { describe, it } from "node:test";
import fs from "node:fs";
import path from "node:path";
import {
  computeScrubTime,
  parseByteRange,
  shouldApplyExternalSeek,
  shouldIgnoreStaleTimeUpdate,
  syncSingleClipDuration,
} from "../src/lib/playbackSync.ts";

describe("Main timeline seek & scrubbing fixes", () => {
  it("computeScrubTime subtracts right padding so playhead aligns with pointer", () => {
    // Container rect width = 1024px including 24px right padding => track content width = 1000px
    assert.equal(computeScrubTime(500, 0, 1024, 24, 600), 300);
    assert.equal(computeScrubTime(1000, 0, 1024, 24, 600), 600);
    assert.equal(computeScrubTime(-10, 0, 1024, 24, 600), 0);
  });

  it("shouldApplyExternalSeek skips self-reported playback ticks to prevent stutter loop", () => {
    // Natural playback tick reported timelineTime=10.4, video is now at 10.75 (>0.3s drift):
    // must NOT seek video backwards!
    assert.equal(shouldApplyExternalSeek(10.75, 10.4, 10.4, 10.4), false);

    // Explicit user seek to 120.0 while lastReported was 10.4: MUST seek!
    assert.equal(shouldApplyExternalSeek(10.75, 120.0, 10.4, 120.0), true);

    // User seeks within 0.02s of current video position: no-op
    assert.equal(shouldApplyExternalSeek(120.01, 120.0, 10.4, 120.0), false);
  });

  it("shouldIgnoreStaleTimeUpdate drops old pre-seek timeupdate frames until seek settles", () => {
    // Pending user seek to 120s; stale frame at 10.5s must be ignored
    assert.equal(shouldIgnoreStaleTimeUpdate(10.5, 120.0), true);
    // Once video reaches ~120s, resume reporting
    assert.equal(shouldIgnoreStaleTimeUpdate(120.1, 120.0), false);
    // No pending seek => never ignore
    assert.equal(shouldIgnoreStaleTimeUpdate(10.5, null), false);
  });

  it("syncSingleClipDuration updates single clip duration & endOffset so seeking is never clamped at stale 60s", () => {
    const staleClips = [
      {
        id: "clip_1",
        title: "Lecture",
        fileName: "lecture.mp4",
        url: "blob:http://localhost/abc",
        duration: 60,
        startOffset: 0,
        endOffset: 60,
      },
    ];
    const updated = syncSingleClipDuration(staleClips, 602.4);
    assert.equal(updated[0].duration, 602.4);
    assert.equal(updated[0].endOffset, 602.4);
    assert.equal(updated[0].startOffset, 0);
  });

  it("parseByteRange handles open-ended chunks, suffix ranges, and rejects out-of-bounds cleanly", () => {
    const fileSize = 50 * 1024 * 1024; // 50MB
    const open = parseByteRange("bytes=0-", fileSize, 2 * 1024 * 1024);
    assert.equal(open.kind, "partial");
    assert.equal(open.start, 0);
    assert.equal(open.end, 2 * 1024 * 1024 - 1);

    const suffix = parseByteRange("bytes=-500", fileSize);
    assert.equal(suffix.kind, "partial");
    assert.equal(suffix.start, fileSize - 500);
    assert.equal(suffix.end, fileSize - 1);

    const invalid = parseByteRange(`bytes=${fileSize + 10}-`, fileSize);
    assert.equal(invalid.kind, "invalid");
  });

  it("StudioTimeline does not yank playhead back to seg.start on segment click after scrubbing", () => {
    const timelineSrc = fs.readFileSync(
      path.resolve(process.cwd(), "src/components/StudioTimeline.tsx"),
      "utf-8"
    );
    assert.match(timelineSrc, /computeScrubTime/);
    assert.match(timelineSrc, /onDoubleClick/);
    assert.doesNotMatch(
      timelineSrc,
      /onClick=\{\(e\)\s*=>\s*\{\s*e\.stopPropagation\(\);\s*onSelectSegment\(seg\.id\);\s*onSeek\(seg\.start\);/
    );
  });

  it("page.tsx syncs joinedVideos duration and uses authorizedUrl in handleAddVideo", () => {
    const pageSrc = fs.readFileSync(
      path.resolve(process.cwd(), "src/app/page.tsx"),
      "utf-8"
    );
    assert.match(pageSrc, /syncSingleClipDuration/);
    const addVideoStart = pageSrc.indexOf("const handleAddVideo =");
    const addVideoChunk = pageSrc.slice(addVideoStart, addVideoStart + 4500);
    const joinedBlocks = [...addVideoChunk.matchAll(/setJoinedVideos\(\[([\s\S]*?)\]\);/g)].map(
      (m) => m[1]
    );
    assert.equal(joinedBlocks.length, 2, "handleAddVideo should have 2 setJoinedVideos calls");
    for (const block of joinedBlocks) {
      assert.ok(block.includes("url: authorizedUrl"), "setJoinedVideos in handleAddVideo must use authorizedUrl");
      assert.ok(!block.includes("url: newVideo.url"), "setJoinedVideos must not drop ticket by using newVideo.url");
    }
  });

  it("VideoCanvasViewport uses playbackSync guards, handles onSeeked, and preserves live blob URLs", () => {
    const vpSrc = fs.readFileSync(
      path.resolve(process.cwd(), "src/components/VideoCanvasViewport.tsx"),
      "utf-8"
    );
    assert.match(vpSrc, /shouldApplyExternalSeek/);
    assert.match(vpSrc, /shouldIgnoreStaleTimeUpdate/);
    assert.match(vpSrc, /onSeeked=/);
    assert.match(vpSrc, /rawUrl\.startsWith\("blob:"\)/);
  });
});
