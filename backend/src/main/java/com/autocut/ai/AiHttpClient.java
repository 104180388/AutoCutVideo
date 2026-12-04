package com.autocut.ai;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Giao diện gọi HTTP nhẹ dùng HttpURLConnection chuẩn JDK để không mở selector loopback khi khởi tạo bean.
 */
@FunctionalInterface
public interface AiHttpClient {

    record ResponseData(int statusCode, String body) {
    }

    ResponseData execute(String method, String url, Map<String, String> headers, String body) throws IOException;

    static AiHttpClient defaultClient() {
        return (method, url, headers, body) -> {
            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(20000);
            if (headers != null) {
                headers.forEach(conn::setRequestProperty);
            }
            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respBody = "";
            if (stream != null) {
                try (InputStream in = stream) {
                    respBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            return new ResponseData(status, respBody);
        };
    }
}
