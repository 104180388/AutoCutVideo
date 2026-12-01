package com.autocut.pipeline;

import com.autocut.job.JobContext;
import com.autocut.job.JobType;
import com.autocut.job.RetryableJobException;
import com.autocut.service.PythonRuntime;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * F10 FR-4/FR-4b: đọc stdout của Python theo từng dòng.
 *
 * <p>Các test dùng script Python thật (không mock), vì lỗi thật cần chặn là lỗi
 * vận hành: pipe đầy, dòng bị cắt đôi, tiến trình con không bị giết. Mock
 * {@code Process} sẽ không phát hiện được loại lỗi đó.
 */
class PythonRunnerTest {

    @TempDir
    Path tempDir;

    /** Ghi script ra đĩa rồi trả đường dẫn — Windows cần đuôi .py. */
    private Path script(String name, String body) throws Exception {
        Path file = tempDir.resolve(name + ".py");
        Files.writeString(file, body, StandardCharsets.UTF_8);
        return file;
    }

    private JobContext ctx(List<String> progressSeen) {
        return new JobContext(UUID.randomUUID(), 42L, "test-worker", 1, JobType.ANALYZE, "{}",
                (c, percent, message) -> progressSeen.add(percent + "|" + message));
    }

    private List<String> command(Path script) {
        List<String> cmd = new ArrayList<>();
        cmd.add(PythonRuntime.resolvePythonExecutable());
        cmd.add(script.toAbsolutePath().toString());
        return cmd;
    }

    @Test
    void parsesProgressLines_andForwardsToContext() throws Exception {
        Path py = script("progress", String.join("\n",
                "import sys",
                "for i in range(0, 101, 20):",
                "    print('@@PROGRESS {\"stage\":\"whisper\",\"percent\":%d,\"message\":\"buoc %d\"}' % (i, i), flush=True)",
                "print('dong log thuong', flush=True)"));

        List<String> seen = new ArrayList<>();
        PythonRunner runner = new PythonRunner();
        PythonRunner.Result result = runner.run(command(py), tempDir, ctx(seen), Duration.ofSeconds(60));

        Assertions.assertEquals(6, seen.size(), "Phải nhận đủ 6 mốc tiến độ: " + seen);
        Assertions.assertEquals("0|buoc 0", seen.get(0));
        Assertions.assertEquals("100|buoc 100", seen.get(seen.size() - 1));
        Assertions.assertTrue(result.logLines().contains("dong log thuong"),
                "Dòng không phải tiến độ phải vào log, không được mất");
    }

    @Test
    void manyLogLines_doNotDeadlock() throws Exception {
        // 20.000 dòng — vượt xa bộ đệm pipe (64KB trên Windows). Nếu đọc sau khi
        // tiến trình kết thúc thì tiến trình con chặn ở lần ghi và test treo.
        Path py = script("flood", String.join("\n",
                "import sys",
                "for i in range(20000):",
                "    print('dong log rat dai ' + 'x' * 40, flush=True)",
                "print('@@PROGRESS {\"stage\":\"segment\",\"percent\":100,\"message\":\"xong\"}', flush=True)"));

        List<String> seen = new ArrayList<>();
        PythonRunner runner = new PythonRunner();
        PythonRunner.Result result = runner.run(command(py), tempDir, ctx(seen), Duration.ofSeconds(120));

        Assertions.assertEquals(1, seen.size(), "Phải nhận mốc tiến độ cuối: " + seen);
        Assertions.assertEquals(20000, result.logLines().size(), "Không được mất dòng log nào");
    }

    @Test
    void collectsWarnLines_intoResultWarnings() throws Exception {
        Path py = script("warn", String.join("\n",
                "print('@@WARN {\"code\":\"DIARIZATION_SKIPPED\",\"message\":\"khong tach duoc nguoi noi\"}', flush=True)",
                "print('@@WARN {\"code\":\"LOW_QUALITY\",\"message\":\"am thanh yeu\"}', flush=True)"));

        PythonRunner.Result result = new PythonRunner()
                .run(command(py), tempDir, ctx(new ArrayList<>()), Duration.ofSeconds(60));

        Assertions.assertEquals(2, result.warnings().size());
        Assertions.assertEquals("DIARIZATION_SKIPPED", result.warnings().get(0).path("code").asText());
        Assertions.assertEquals("LOW_QUALITY", result.warnings().get(1).path("code").asText());
    }

    @Test
    void forwardsUsageLines_toAiUsageService() throws Exception {
        Path py = script("usage", "print('@@USAGE {\"feature\":\"ANALYZE\",\"provider\":\"gemini\","
                + "\"model\":\"m\",\"inputTokens\":100,\"outputTokens\":20}', flush=True)");

        List<Integer> tokens = new ArrayList<>();
        PythonRunner runner = new PythonRunner(usage -> tokens.add(usage.path("inputTokens").asInt()));
        runner.run(command(py), tempDir, ctx(new ArrayList<>()), Duration.ofSeconds(60));

        Assertions.assertEquals(List.of(100), tokens);
    }

    @Test
    void errorLineWithCode_setsCode_nonRetryable() throws Exception {
        Path py = script("err", String.join("\n",
                "print('@@ERROR {\"code\":\"TRANSCRIPT_TOO_LONG\",\"message\":\"qua dai\"}', flush=True)",
                "raise SystemExit(0)"));

        PythonRunner runner = new PythonRunner();
        PythonJobException ex = Assertions.assertThrows(PythonJobException.class,
                () -> runner.run(command(py), tempDir, ctx(new ArrayList<>()), Duration.ofSeconds(60)));

        Assertions.assertEquals("TRANSCRIPT_TOO_LONG", ex.getCode(),
                "jobs.error_code phải đúng mã Python báo, không phải mã chung");
        Assertions.assertEquals("qua dai", ex.getMessage());
    }

    @Test
    void exitCode2_isNonRetryable() throws Exception {
        Path py = script("exit2", "raise SystemExit(2)");

        PythonRunner runner = new PythonRunner();
        Assertions.assertThrows(PythonJobException.class,
                () -> runner.run(command(py), tempDir, ctx(new ArrayList<>()), Duration.ofSeconds(60)),
                "Mã 2 = lỗi đầu vào, chạy lại cũng hỏng nên không được thử lại");
    }

    @Test
    void exitCode3_isRetryable() throws Exception {
        Path py = script("exit3", "raise SystemExit(3)");

        PythonRunner runner = new PythonRunner();
        Assertions.assertThrows(RetryableJobException.class,
                () -> runner.run(command(py), tempDir, ctx(new ArrayList<>()), Duration.ofSeconds(60)),
                "Mã 3 = lỗi tạm thời, phải đẩy lại hàng đợi");
    }

    @Test
    void timeout_destroysProcess_andThrowsRetryable() throws Exception {
        Path py = script("hang", String.join("\n",
                "import time",
                "print('bat dau', flush=True)",
                "time.sleep(120)"));

        List<String> seen = new ArrayList<>();
        PythonRunner runner = new PythonRunner();
        long start = System.currentTimeMillis();

        Assertions.assertThrows(RetryableJobException.class,
                () -> runner.run(command(py), tempDir, ctx(seen), Duration.ofMillis(1500)));

        long elapsed = System.currentTimeMillis() - start;
        // Nếu destroy không ăn, test treo tới 120 giây.
        Assertions.assertTrue(elapsed < 30_000,
                "Phải dừng trong vài giây, thực tế " + elapsed + "ms — tiến trình con chưa bị giết");
    }

    @Test
    void malformedProgressLine_isIgnored_notFatal() throws Exception {
        Path py = script("badjson", String.join("\n",
                "print('@@PROGRESS {khong phai json', flush=True)",
                "print('@@PROGRESS {\"stage\":\"whisper\",\"percent\":50,\"message\":\"ok\"}', flush=True)"));

        List<String> seen = new ArrayList<>();
        new PythonRunner().run(command(py), tempDir, ctx(seen), Duration.ofSeconds(60));

        Assertions.assertEquals(1, seen.size(), "Dòng hỏng bị bỏ, dòng đúng vẫn phải nhận");
        Assertions.assertEquals("50|ok", seen.get(0));
    }
}
