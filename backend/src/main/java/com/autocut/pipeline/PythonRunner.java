package com.autocut.pipeline;

import com.autocut.job.JobContext;
import com.autocut.job.RetryableJobException;
import com.autocut.service.PythonRuntime;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chạy module Python AI và đọc tiến độ theo từng dòng (F10 FR-4).
 *
 * <p><b>Vì sao phải đọc theo dòng chứ không {@code readAllBytes()}:</b> pipe của
 * hệ điều hành chỉ đệm vài chục KB. Whisper in vài nghìn dòng log là đầy, tiến
 * trình Python chặn ở lần ghi kế tiếp và treo vĩnh viễn — code cũ dùng
 * {@code readAllBytes()} sau {@code waitFor} nên không bao giờ thấy tiến độ, chỉ
 * thấy log sau khi xong (nếu kịp).
 *
 * <p>Bốn tiền tố được nhận diện (FR-4, FR-4b):
 * <ul>
 *   <li>{@code @@PROGRESS} — đẩy vào {@link JobContext#updateProgress}</li>
 *   <li>{@code @@WARN} — gom vào {@link Result#warnings()}</li>
 *   <li>{@code @@USAGE} — chuyển cho {@link UsageSink} (F15, phụ thuộc mềm)</li>
 *   <li>{@code @@ERROR} — lỗi có mã, không thử lại</li>
 * </ul>
 */
@Component
public class PythonRunner {

    private static final Logger log = LoggerFactory.getLogger(PythonRunner.class);

    static final String P_PROGRESS = "@@PROGRESS ";
    static final String P_WARN = "@@WARN ";
    static final String P_USAGE = "@@USAGE ";
    static final String P_ERROR = "@@ERROR ";

    /** Mã thoát theo FR §6.4: 2 = lỗi đầu vào, 3 = lỗi tạm thời. */
    static final int EXIT_BAD_INPUT = 2;
    static final int EXIT_TRANSIENT = 3;

    private final ObjectMapper mapper = new ObjectMapper();

    /** Bộ thu dòng {@code @@USAGE}; F15 chưa có nên mặc định bỏ qua. */
    public interface UsageSink {
        void record(JsonNode usage);

        UsageSink NONE = usage -> { };
    }

    /** Kết quả một lần chạy. */
    public record Result(int exitCode, List<JsonNode> warnings, List<String> logLines) { }

    private final UsageSink usageSink;

    /**
     * Constructor Spring dùng.
     *
     * <p>{@link UsageSink} là phụ thuộc mềm: F15 mới khai bean thật, còn bây giờ
     * chưa có. Dùng {@code ObjectProvider} thay vì {@code @Autowired(required=false)}
     * trên tham số để Spring không hỏng khi không tìm thấy bean — và khi F15 thêm
     * bean thì nó tự được nạp, không phải sửa file này.
     */
    @Autowired
    public PythonRunner(ObjectProvider<UsageSink> usageSink) {
        this.usageSink = usageSink.getIfAvailable(() -> UsageSink.NONE);
    }

    /** Không có bộ thu token — dùng trong test và cho job không cần báo usage. */
    public PythonRunner() {
        this.usageSink = UsageSink.NONE;
    }

    /** Dùng trong test khi cần cắm bộ thu token giả. */
    public PythonRunner(UsageSink usageSink) {
        this.usageSink = usageSink != null ? usageSink : UsageSink.NONE;
    }

    /**
     * Chạy lệnh, đọc stdout theo dòng tới khi tiến trình kết thúc hoặc quá hạn.
     *
     * @param command lệnh đầy đủ (phần tử đầu là đường dẫn python)
     * @param workDir thư mục làm việc, thường là gốc dự án (Python cần {@code PYTHONPATH=.})
     * @param ctx     bối cảnh job để báo tiến độ và đăng ký tiến trình con
     * @param timeout hạn theo FR-9
     * @throws RetryableJobException khi quá hạn hoặc lỗi tạm thời
     * @throws PythonJobException    khi Python thoát bằng mã lỗi đầu vào hoặc {@code @@ERROR}
     */
    public Result run(List<String> command, Path workDir, JobContext ctx, Duration timeout)
            throws IOException, InterruptedException {

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.environment().put("PYTHONPATH", ".");
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        // Gộp stderr vào stdout: Python in traceback ra stderr, nếu không đọc thì
        // chính stderr cũng đầy pipe và gây treo tương tự.
        pb.redirectErrorStream(true);

        Process process = pb.start();
        ctx.registerProcess(process);

        List<JsonNode> warnings = new ArrayList<>();
        List<String> logLines = new ArrayList<>();
        AtomicBoolean sawProgress = new AtomicBoolean(false);
        String[] errorLine = new String[1];

        // Đọc trên luồng riêng: hàm này là chỗ duy nhất giữ pipe luôn rỗng.
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    handleLine(line, ctx, warnings, logLines, sawProgress, errorLine);
                }
            } catch (IOException ex) {
                log.warn("Dừng đọc stdout Python: {}", ex.getMessage());
            }
        }, "python-stdout-" + ctx.getJobId());
        reader.setDaemon(true);
        reader.start();

        boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            // destroyForcibly trước rồi mới join: nếu join trước, luồng đọc còn
            // chờ readLine trên pipe đang mở và ta treo theo.
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
            reader.join(2000);
            throw new RetryableJobException("PYTHON_TIMEOUT",
                    "Tiến trình AI vượt quá " + timeout.toMinutes() + " phút nên đã bị dừng.");
        }

        reader.join(5000);
        int exit = process.exitValue();

        if (errorLine[0] != null) {
            throw new PythonJobException(parseCode(errorLine[0], "PYTHON_FAILED"),
                    parseMessage(errorLine[0], "Module AI báo lỗi."));
        }
        if (exit == EXIT_BAD_INPUT) {
            throw new PythonJobException("AI_BAD_INPUT",
                    lastLine(logLines, "Tệp đầu vào không hợp lệ nên không thể xử lý."));
        }
        if (exit == EXIT_TRANSIENT) {
            throw new RetryableJobException("AI_TRANSIENT",
                    lastLine(logLines, "Dịch vụ AI tạm thời không phản hồi."));
        }
        if (exit != 0) {
            throw new PythonJobException("AI_FAILED",
                    lastLine(logLines, "Module AI thoát với mã " + exit + "."));
        }
        return new Result(exit, warnings, logLines);
    }

    private void handleLine(String line, JobContext ctx, List<JsonNode> warnings,
                            List<String> logLines, AtomicBoolean sawProgress, String[] errorLine) {
        if (line.startsWith(P_PROGRESS)) {
            JsonNode node = readJson(line.substring(P_PROGRESS.length()));
            if (node != null) {
                sawProgress.set(true);
                ctx.updateProgress(node.path("percent").asInt(0), node.path("message").asText(""));
            }
            return;
        }
        if (line.startsWith(P_WARN)) {
            JsonNode node = readJson(line.substring(P_WARN.length()));
            if (node != null) {
                warnings.add(node);
            }
            return;
        }
        if (line.startsWith(P_USAGE)) {
            JsonNode node = readJson(line.substring(P_USAGE.length()));
            if (node != null) {
                usageSink.record(node);
            }
            return;
        }
        if (line.startsWith(P_ERROR)) {
            errorLine[0] = line.substring(P_ERROR.length());
            return;
        }
        logLines.add(line);
        log.debug("[python] {}", line);
    }

    private JsonNode readJson(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception ex) {
            log.warn("Dòng tiến độ không phải JSON hợp lệ, bỏ qua: {}", json);
            return null;
        }
    }

    private static String parseCode(String json, String fallback) {
        try {
            return new ObjectMapper().readTree(json).path("code").asText(fallback);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static String parseMessage(String json, String fallback) {
        try {
            return new ObjectMapper().readTree(json).path("message").asText(fallback);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private static String lastLine(List<String> lines, String fallback) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            String candidate = lines.get(i);
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return fallback;
    }
}
