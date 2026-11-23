package cn.net.pap.example.baidupan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 百度网盘开放平台客户端：设备码登录、递归列目录、获取直链。
 * 只能访问 /apps/&lt;应用目录名&gt;；token 缓存在 ~/.pap4j/baidupan/token-&lt;hash&gt;.json。
 */
final class BaiduPanClient {

    private static final Logger log = LoggerFactory.getLogger(BaiduPanClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String USER_AGENT = "pan.baidu.com";
    private static final String DEFAULT_OAUTH = "https://openapi.baidu.com/oauth/2.0";
    private static final String DEFAULT_XPAN = "https://pan.baidu.com/rest/2.0/xpan";
    private static final int PAGE_SIZE = 1000;
    private static final long SECOND = 1000L;
    private static final long REFRESH_SKEW = 5 * 60L * SECOND;
    private static final long DEFAULT_EXPIRES = 1800L;

    private final HttpClient http;
    private final String apiKey;
    private final String secretKey;
    private final DownloadMonitor monitor;
    private final Path tokenFile;
    private final String oauthUrl = System.getProperty("baidupan.oauth.url", DEFAULT_OAUTH);
    private final String xpanUrl = System.getProperty("baidupan.xpan.url", DEFAULT_XPAN);

    private String accessToken = "";
    private String refreshToken = "";
    private long expiresAt;

    BaiduPanClient(HttpClient http, String apiKey, String secretKey, DownloadMonitor monitor) {
        this.http = http;
        this.apiKey = apiKey;
        this.secretKey = secretKey;
        this.monitor = monitor;
        this.tokenFile = Path.of(System.getProperty("user.home"), ".pap4j", "baidupan",
                "token-" + Integer.toHexString(apiKey.hashCode()) + ".json");
    }

    void login() throws IOException {
        if (loadToken() && System.currentTimeMillis() + REFRESH_SKEW < expiresAt) {
            monitor.notice("复用本地授权缓存");
            return;
        }
        if (!refreshToken.isBlank()) {
            try {
                refresh();
                return;
            } catch (ApiException | IOException e) {
                log.error("[BaiduPan-Auth] refresh_token 续期失败, 转为设备码授权", e);
            }
        }
        deviceCodeLogin();
    }

    List<RemoteFile> listTree(String remoteDir) throws IOException {
        List<RemoteFile> files = new ArrayList<>(256);
        Deque<String> pending = new ArrayDeque<>(List.of(remoteDir));
        while (!pending.isEmpty()) {
            String dir = pending.poll();
            int start = 0;
            while (true) {
                JsonNode list = api(xpanUrl + "/file?method=list&access_token={token}&dir=" + encode(dir)
                        + "&start=" + start + "&limit=" + PAGE_SIZE + "&order=name&desc=0").path("list");
                for (JsonNode item : list) {
                    RemoteFile entry = new RemoteFile(item.path("fs_id").asLong(), item.path("path").asText(),
                            item.path("isdir").asInt() == 1, item.path("size").asLong());
                    if (entry.directory()) {
                        pending.add(entry.path());
                    } else {
                        files.add(entry);
                    }
                }
                if (list.size() < PAGE_SIZE) {
                    break;
                }
                start += PAGE_SIZE;
            }
        }
        return files;
    }

    String dlink(long fsId) throws IOException {
        JsonNode json = api(xpanUrl + "/multimedia?method=filemetas&access_token={token}&fsids=[" + fsId + "]&dlink=1&extra=1");
        // 线上返回 list，部分旧文档/网关返回 info，两者都兼容
        JsonNode metas = json.has("list") ? json.path("list") : json.path("info");
        String link = metas.path(0).path("dlink").asText();
        if (link.isEmpty()) {
            throw new ApiException("获取 dlink 失败(fs_id=" + fsId + "), 可能没有下载权限");
        }
        return link.contains("access_token=") ? link : link + "&access_token=" + encode(accessToken);
    }

    private JsonNode api(String urlTemplate) throws IOException {
        JsonNode json = getJson(urlTemplate.replace("{token}", encode(accessToken)));
        int errno = json.path("errno").asInt();
        if (errno == 0) {
            return json;
        }
        if (errno == -6 || errno == 111) {
            log.error("[BaiduPan-Api] access_token 失效(errno={}), 刷新后重试", errno);
            refresh();
            json = getJson(urlTemplate.replace("{token}", encode(accessToken)));
            if (json.path("errno").asInt() == 0) {
                return json;
            }
        }
        throw new ApiException("接口错误 errno=" + errno + " " + json.path("errmsg").asText());
    }

    private JsonNode getJson(String url) throws IOException {
        HttpGet get = new HttpGet(url);
        get.setHeader("User-Agent", USER_AGENT);
        try (CloseableHttpResponse response = (CloseableHttpResponse) http.execute(get)) {
            return response.getEntity() == null
                    ? MAPPER.createObjectNode()
                    : MAPPER.readTree(response.getEntity().getContent());
        }
    }

    private void refresh() throws IOException {
        if (refreshToken.isBlank()) {
            throw new ApiException("本地没有 refresh_token, 需要重新授权");
        }
        applyToken(getJson(oauthUrl + "/token?grant_type=refresh_token&refresh_token=" + encode(refreshToken)
                + "&client_id=" + encode(apiKey) + "&client_secret=" + encode(secretKey)), refreshToken);
        monitor.notice("授权已续期");
    }

    private void deviceCodeLogin() throws IOException {
        JsonNode device = getJson(oauthUrl + "/device/code?response_type=device_code&client_id="
                + encode(apiKey) + "&scope=basic%2Cnetdisk");
        if (!device.path("error").asText().isEmpty()) {
            throw new ApiException("设备码申请失败: " + device.path("error").asText());
        }
        String deviceCode = device.path("device_code").asText();
        long interval = Math.max(1L, device.path("interval").asLong(5L));
        long expiresIn = device.path("expires_in").asLong(DEFAULT_EXPIRES);
        monitor.notice("""

                ================ 百度网盘授权 ================
                1) 浏览器打开: %s
                2) 输入授权码: %s
                3) 授权后本终端自动继续（有效期 %d 分钟）
                ==============================================""".formatted(
                device.path("verification_url").asText(), device.path("user_code").asText(), expiresIn / 60L));

        long deadline = System.currentTimeMillis() + expiresIn * SECOND;
        while (System.currentTimeMillis() < deadline) {
            sleep(interval * SECOND);
            JsonNode json = getJson(oauthUrl + "/token?grant_type=device_token&code=" + encode(deviceCode)
                    + "&client_id=" + encode(apiKey) + "&client_secret=" + encode(secretKey));
            String error = json.path("error").asText();
            if (error.isEmpty()) {
                applyToken(json, json.path("refresh_token").asText());
                monitor.notice("授权成功");
                return;
            }
            if (!"authorization_pending".equals(error) && !"slow_down".equals(error)) {
                throw new ApiException("授权失败: " + error + " " + json.path("error_description").asText());
            }
        }
        throw new ApiException("授权超时, 请重新执行命令");
    }

    private void applyToken(JsonNode json, String fallbackRefreshToken) throws IOException {
        String token = json.path("access_token").asText();
        if (token.isEmpty()) {
            throw new ApiException("授权接口未返回 access_token: " + json.path("error_description").asText());
        }
        accessToken = token;
        String newRefresh = json.path("refresh_token").asText();
        refreshToken = newRefresh.isEmpty() ? fallbackRefreshToken : newRefresh;
        expiresAt = System.currentTimeMillis() + json.path("expires_in").asLong(DEFAULT_EXPIRES) * SECOND;
        ObjectNode cached = MAPPER.createObjectNode()
                .put("access_token", accessToken)
                .put("refresh_token", refreshToken)
                .put("expires_at", expiresAt);
        Files.createDirectories(tokenFile.getParent());
        Files.writeString(tokenFile, MAPPER.writeValueAsString(cached));
    }

    private boolean loadToken() {
        if (!Files.isRegularFile(tokenFile)) {
            return false;
        }
        try {
            JsonNode json = MAPPER.readTree(Files.readString(tokenFile));
            accessToken = json.path("access_token").asText();
            refreshToken = json.path("refresh_token").asText();
            expiresAt = json.path("expires_at").asLong();
            return !accessToken.isEmpty();
        } catch (IOException | RuntimeException e) {
            log.error("[BaiduPan-Auth] 读取本地 token 缓存失败, 将重新授权: {}", tokenFile, e);
            return false;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[BaiduPan-Auth] 等待授权被中断", e);
            throw new ApiException("等待授权被中断");
        }
    }

    record RemoteFile(long fsId, String path, boolean directory, long size) {
    }

    static class ApiException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ApiException(String message) {
            super(message);
        }
    }
}
