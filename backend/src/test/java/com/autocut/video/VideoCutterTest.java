package com.autocut.video;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VideoCutterTest {

    private VideoCutter videoCutter;
    private VideoProps props;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        props = new VideoProps("ffprobe", "ffmpeg", 10, 60);
        videoCutter = new VideoCutter(props);
    }

    @Test
    @DisplayName("Cat voi tep nguon khong ton tai: Tra ve that bai, ma loi FILE_NOT_FOUND")
    void testCut_MissingInputFile() {
        File missingInput = tempDir.resolve("missing_source.mp4").toFile();
        File output = tempDir.resolve("output.mp4").toFile();

        CutResult result = videoCutter.cut(missingInput, output, 0.0, 10.0);

        assertNotNull(result);
        assertFalse(result.success());
        assertEquals(ErrorCode.FILE_NOT_FOUND, result.errorCode());
        assertTrue(result.executionTimeMs() >= 0);
    }

    @Test
    @DisplayName("Cat voi tep nguon rong 0-byte: Tra ve that bai, ma loi FILE_EMPTY")
    void testCut_ZeroByteInputFile() throws IOException {
        Path emptySource = tempDir.resolve("empty_source.mp4");
        Files.createFile(emptySource);

        File output = tempDir.resolve("output.mp4").toFile();

        CutResult result = videoCutter.cut(emptySource.toFile(), output, 0.0, 10.0);

        assertNotNull(result);
        assertFalse(result.success());
        assertEquals(ErrorCode.FILE_EMPTY, result.errorCode());
    }

    @Test
    @DisplayName("Cat voi start am: Tra ve that bai, ma loi INVALID_TIME_RANGE")
    void testCut_InvalidTimeRange_NegativeStart() throws IOException {
        Path source = tempDir.resolve("source.mp4");
        Files.writeString(source, "dummy content");

        File output = tempDir.resolve("output.mp4").toFile();

        CutResult result = videoCutter.cut(source.toFile(), output, -5.0, 10.0);

        assertNotNull(result);
        assertFalse(result.success());
        assertEquals(ErrorCode.INVALID_TIME_RANGE, result.errorCode());
    }

    @Test
    @DisplayName("Cat voi end <= start: Tra ve that bai, ma loi INVALID_TIME_RANGE")
    void testCut_InvalidTimeRange_EndLessEqualStart() throws IOException {
        Path source = tempDir.resolve("source.mp4");
        Files.writeString(source, "dummy content");

        File output = tempDir.resolve("output.mp4").toFile();

        CutResult result1 = videoCutter.cut(source.toFile(), output, 10.0, 10.0);
        assertFalse(result1.success());
        assertEquals(ErrorCode.INVALID_TIME_RANGE, result1.errorCode());

        CutResult result2 = videoCutter.cut(source.toFile(), output, 15.0, 10.0);
        assertFalse(result2.success());
        assertEquals(ErrorCode.INVALID_TIME_RANGE, result2.errorCode());
    }

    @Test
    @DisplayName("Tu dong tao thu muc con long nhau khi cat clip")
    void testCut_AutoCreateParentDirectories() throws IOException {
        Path source = tempDir.resolve("source.mp4");
        Files.writeString(source, "dummy content");

        // Duong dan long nhieu cap: sub/folder/clip.mp4
        File nestedOutput = tempDir.resolve("sub").resolve("folder").resolve("clip.mp4").toFile();
        assertFalse(nestedOutput.getParentFile().exists());

        // Chay lenh cat (se that bai vi ffmpeg gia hoac file dummy, nhung thu muc cha phai duoc tao)
        videoCutter.cut(source.toFile(), nestedOutput, 0.0, 10.0);

        assertTrue(nestedOutput.getParentFile().exists(), "Thu muc cha cua tep xuat ra phai duoc tu dong tao");
    }

    @Test
    @DisplayName("Hàm kẹp biên clamp: Giá trị nằm trong [min, max] được giữ nguyên")
    void testClamp_ValueInsideRange() {
        double result = VideoCutter.clamp(5.0, 0.0, 10.0);
        assertEquals(5.0, result, 0.0001);
    }

    @Test
    @DisplayName("Hàm kẹp biên clamp: Giá trị nhỏ hơn min được kẹp về min (chống âm đầu)")
    void testClamp_ValueBelowMin() {
        double result = VideoCutter.clamp(-0.3, 0.0, 10.0);
        assertEquals(0.0, result, 0.0001);

        double startNearZero = 0.1;
        double paddingStart = 0.3;
        double padded = VideoCutter.clamp(startNearZero - paddingStart, 0.0, 10.0);
        assertEquals(0.0, padded, 0.0001);
    }

    @Test
    @DisplayName("Hàm kẹp biên clamp: Giá trị lớn hơn max được kẹp về duration (chống vượt trần)")
    void testClamp_ValueAboveMax() {
        double result = VideoCutter.clamp(12.5, 0.0, 10.0);
        assertEquals(10.0, result, 0.0001);

        double endNearDuration = 9.8;
        double paddingEnd = 0.5;
        double duration = 10.0;
        double padded = VideoCutter.clamp(endNearDuration + paddingEnd, 0.0, duration);
        assertEquals(10.0, padded, 0.0001);
    }

    @Test
    @DisplayName("Kiểm tra thông số padding_start (0.3s) và padding_end (0.5s) mặc định")
    void testEffectivePadding_DefaultValues() {
        assertEquals(0.3, videoCutter.getEffectivePaddingStart(), 0.0001);
        assertEquals(0.5, videoCutter.getEffectivePaddingEnd(), 0.0001);
    }

    @Test
    @DisplayName("Kiểm tra thông số padding tùy chỉnh qua VideoProps")
    void testEffectivePadding_CustomProps() {
        VideoProps customProps = new VideoProps("ffprobe", "ffmpeg", 10, 60, 0.4, 0.8);
        VideoCutter customCutter = new VideoCutter(customProps);

        assertEquals(0.4, customCutter.getEffectivePaddingStart(), 0.0001);
        assertEquals(0.8, customCutter.getEffectivePaddingEnd(), 0.0001);
    }

    @Test
    @DisplayName("Cắt danh sách theo lô (cutBatch): Xử lý tuần tự không bị crash khi có clip lỗi")
    void testCutBatch_FaultTolerance() throws IOException {
        Path source = tempDir.resolve("source.mp4");
        Files.writeString(source, "dummy content");

        File out1 = tempDir.resolve("out1.mp4").toFile();
        File out2 = tempDir.resolve("out2.mp4").toFile();

        List<VideoCutter.CutRequest> requests = List.of(
            new VideoCutter.CutRequest(out1, -1.0, 10.0), // loi start am
            new VideoCutter.CutRequest(out2, 20.0, 10.0)  // loi end < start
        );

        List<CutResult> results = videoCutter.cutBatch(source.toFile(), requests);

        assertEquals(2, results.size());
        assertFalse(results.get(0).success());
        assertFalse(results.get(1).success());
        assertEquals(ErrorCode.INVALID_TIME_RANGE, results.get(0).errorCode());
        assertEquals(ErrorCode.INVALID_TIME_RANGE, results.get(1).errorCode());
    }

    // =========================================================================
    // Muc 1 - TDD: Tests cho buildCommand() - Re-encode libx264 + faststart
    // =========================================================================

    @Test
    @DisplayName("buildCommand: Phai dung libx264 va aac de re-encode (triet tieu I-Frame den hinh)")
    void testBuildCommand_UsesLibx264AndAac() {
        File input = tempDir.resolve("in.mp4").toFile();
        File output = tempDir.resolve("out.mp4").toFile();

        List<String> cmd = videoCutter.buildCommand(input, output, "0.000", "10.000");

        assertTrue(cmd.contains("libx264"), "Phai dung codec video libx264 de re-encode");
        assertTrue(cmd.contains("aac"),     "Phai dung codec audio aac de re-encode");
    }

    @Test
    @DisplayName("buildCommand: Phai chua -movflags +faststart de toi uu phat web")
    void testBuildCommand_ContainsMovflagsFaststart() {
        File input = tempDir.resolve("in.mp4").toFile();
        File output = tempDir.resolve("out.mp4").toFile();

        List<String> cmd = videoCutter.buildCommand(input, output, "5.123", "15.456");

        assertTrue(cmd.contains("-movflags"), "Thieu flag -movflags");
        assertTrue(cmd.contains("+faststart"), "Thieu gia tri +faststart");

        // Kiem tra thu tu: -movflags phai dung truoc +faststart
        int idxFlag = cmd.indexOf("-movflags");
        int idxVal  = cmd.indexOf("+faststart");
        assertEquals(idxFlag + 1, idxVal, "-movflags va +faststart phai lien tiep nhau");
    }

    @Test
    @DisplayName("buildCommand: Thoi gian cat dung so thuc double (3 chu so thap phan, Locale.US)")
    void testBuildCommand_UsesDoubleTimestamps() {
        File input = tempDir.resolve("in.mp4").toFile();
        File output = tempDir.resolve("out.mp4").toFile();

        List<String> cmd = videoCutter.buildCommand(input, output, "12.345", "67.890");

        assertTrue(cmd.contains("12.345"), "Moc start phai la so thuc 3 chu so thap phan");
        assertTrue(cmd.contains("67.890"), "Moc end phai la so thuc 3 chu so thap phan");
        // Kiem tra dung dau cham (.), khong dung dau phay (,)
        assertFalse(cmd.stream().anyMatch(s -> s.contains(",")), "Khong duoc dung dau phay - phai dung Locale.US");
    }

    // =========================================================================
    // TDD: Dem tho am thanh (-0.3s / +0.5s) va ham kep bien clamp()
    // =========================================================================

    @Test
    @DisplayName("clamp: Kep gia tri vao khoang [min, max]")
    void testClamp() {
        assertEquals(0.0, videoCutter.clamp(-0.2, 0.0, 100.0), 1e-6);
        assertEquals(50.0, videoCutter.clamp(50.0, 0.0, 100.0), 1e-6);
        assertEquals(100.0, videoCutter.clamp(105.0, 0.0, 100.0), 1e-6);
    }

    @Test
    @DisplayName("calculatePaddedRange: Kep bien duoi ve 0.0 khi start - 0.3 < 0")
    void testCalculatePaddedRange_ClampStartToZero() {
        // start = 0.1s, paddingStart = 0.3s -> phai kep ve 0.0s thay vi -0.2s
        double[] range = videoCutter.calculatePaddedRange(0.1, 5.0, 100.0);
        assertEquals(0.0, range[0], 1e-6, "Moc start phai duoc clamp ve 0.0");
        assertEquals(5.5, range[1], 1e-6, "Moc end phai duoc cong them 0.5s dem tho");
    }

    @Test
    @DisplayName("calculatePaddedRange: Ap dung lui 0.3s va tien 0.5s o giua video")
    void testCalculatePaddedRange_MiddleOfVideo() {
        // start = 10.0s, end = 20.0s -> paddedStart = 9.7s, paddedEnd = 20.5s
        double[] range = videoCutter.calculatePaddedRange(10.0, 20.0, 100.0);
        assertEquals(9.7, range[0], 1e-6, "Moc start phai lui 0.3s");
        assertEquals(20.5, range[1], 1e-6, "Moc end phai tien 0.5s");
    }

    @Test
    @DisplayName("calculatePaddedRange: Kep bien tren ve totalDuration khi end + 0.5 > totalDuration")
    void testCalculatePaddedRange_ClampEndToTotalDuration() {
        // end = 99.8s, duration = 100.0s, paddingEnd = 0.5s -> phai clamp ve 100.0s thay vi 100.3s
        double[] range = videoCutter.calculatePaddedRange(90.0, 99.8, 100.0);
        assertEquals(89.7, range[0], 1e-6, "Moc start phai lui 0.3s");
        assertEquals(100.0, range[1], 1e-6, "Moc end phai duoc clamp ve totalDuration (100.0s)");
    }

    // =========================================================================
    // Ho tro Remote URL (Cloudflare R2 / HTTP)
    // =========================================================================

    @Test
    @DisplayName("isRemoteUrl: Nhan dien chinh xac link HTTP/HTTPS")
    void testIsRemoteUrl() {
        assertTrue(VideoCutter.isRemoteUrl("https://pub-r2.dev/video.mp4"));
        assertTrue(VideoCutter.isRemoteUrl("http://example.com/test.mp4"));
        assertFalse(VideoCutter.isRemoteUrl("C:/videos/local.mp4"));
        assertFalse(VideoCutter.isRemoteUrl("uploads/video.mp4"));
        assertFalse(VideoCutter.isRemoteUrl(""));
        assertFalse(VideoCutter.isRemoteUrl(null));
    }

    @Test
    @DisplayName("buildCommand voi Remote URL: Giu nguyen URL lam input cho FFmpeg")
    void testBuildCommand_RemoteUrl() {
        String remoteUrl = "https://pub-603b1f9629e046de80cf86f3f046ca84.r2.dev/autocut/sample_videos/Vibe-Coding-4.mp4";
        File output = tempDir.resolve("out_remote.mp4").toFile();

        List<String> cmd = videoCutter.buildCommand(remoteUrl, output, "10.000", "25.000");

        int idxInputFlag = cmd.indexOf("-i");
        assertTrue(idxInputFlag >= 0, "Lenh phai co flag -i");
        assertEquals(remoteUrl, cmd.get(idxInputFlag + 1), "Doi so sau -i phai la dung remote URL");
        assertTrue(cmd.contains("libx264"));
        assertTrue(cmd.contains("+faststart"));
    }

    @Test
    @DisplayName("buildCommandFast: Su dung Stream Copy (-c copy) de cat sieu toc khong re-encode")
    void testBuildCommandFast_UsesStreamCopy() {
        File input = tempDir.resolve("in.mp4").toFile();
        File output = tempDir.resolve("out.mp4").toFile();

        List<String> cmd = videoCutter.buildCommandFast(input, output, "0.000", "15.000");

        int idxC = cmd.indexOf("-c");
        assertTrue(idxC >= 0, "Lenh phai co flag -c");
        assertEquals("copy", cmd.get(idxC + 1), "Flag -c phai di kem gia tri copy de stream-copy");
        assertTrue(cmd.contains("+faststart"), "Phai co +faststart de moov atom o dau");
        assertTrue(cmd.contains("make_zero"), "Phai co make_zero de chong lech timestamp");
    }

    @Test
    @DisplayName("calculateCutTimeoutSeconds: Tang timeout dong theo do dai clip cho ca stream-copy va re-encode")
    void testCalculateCutTimeoutSeconds_ScalesWithClipDuration() {
        VideoCutter defaultCutter = new VideoCutter(new VideoProps());

        // Clip ngan 10s: re-encode giu muc nen 300s, stream-copy toi thieu 120s
        assertEquals(300, defaultCutter.calculateCutTimeoutSeconds(10.0, false));
        assertEquals(120, defaultCutter.calculateCutTimeoutSeconds(10.0, true));

        // Clip 8 phut (480s): re-encode >= 1080s (18 phut), stream-copy >= 300s (khong bi cat o 60s)
        assertEquals(1080, defaultCutter.calculateCutTimeoutSeconds(480.0, false));
        assertEquals(300, defaultCutter.calculateCutTimeoutSeconds(480.0, true));
    }
}
