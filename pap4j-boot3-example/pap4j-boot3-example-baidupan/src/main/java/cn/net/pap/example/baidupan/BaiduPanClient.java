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
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 百度网盘开放平台客户端：设备码登录、流式递归列目录、批量获取直链。
 * 只能访问 /apps/&lt;应用目录名&gt;；token 缓存在 ~/.pap4j/baidupan/token-&lt;hash&gt;.json。
 */
final class BaiduPanClient {

    private static final Logger log = LoggerFactory.getLogger(BaiduPanClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final int MAX_BATCH_DLINK = 100;

    private static final String USER_AGENT = "pan.baidu.com";
    private static final String DEFAULT_OAUTH = "https://openapi.baidu.com/oauth/2.0";
    private static final String DEFAULT_XPAN = "https://pan.baidu.com/rest/2.0/xpan";
    private static final int PAGE_SIZE = 1000;
    private static final int MAX_HTTP_RETRIES = 3;
    private static final long BASE_RETRY_MILLIS = 1_000L;
    private static final long SECOND = 1_000L;
    private static final long REFRESH_SKEW = 5 * 60L * SECOND;
    private static final long DEFAULT_EXPIRES = 1_800L;
    private static final int HTTP_OK = 200;
    private static final int HTTP_BAD_REQUEST = 400;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;
    private static final int HTTP_SERVER_ERROR = 500;

    private final HttpClient http;
    private final String apiKey;
    private final String secretKey;
    private final DownloadMonitor monitor;
    private final Path tokenFile;
    private final String oauthUrl = System.getProperty("baidupan.oauth.url", DEFAULT_OAUTH);
    private final String xpanUrl = System.getProperty("baidupan.xpan.url", DEFAULT_XPAN);
    private final Object refreshLock = new Object();

    private volatile String accessToken = "";
    private volatile String refreshToken = "";
    private volatile long expiresAt;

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

    /**
     * 流式递归列目录：每拉回一页文件立即通过回调投递给下游，避免全量驻留内存。
     *
     * @param remoteDir    远端目录
     * @param pageConsumer 单页文件回调（仅包含非目录文件，且列表非空）
     * @throws IOException 网络或接口异常
     */
    void walkTree(String remoteDir, Consumer<List<RemoteFile>> pageConsumer) throws IOException {
        Deque<String> pending = new ArrayDeque<>(List.of(remoteDir));
        while (!pending.isEmpty()) {
            String dir = pending.poll();
            int start = 0;
            while (true) {
                JsonNode list = api(xpanUrl + "/file?method=list&access_token={token}&dir=" + encode(dir)
                        + "&start=" + start + "&limit=" + PAGE_SIZE + "&order=name&desc=0").path("list");
                List<RemoteFile> pageFiles = new ArrayList<>(list.size());
                for (JsonNode item : list) {
                    RemoteFile entry = new RemoteFile(item.path("fs_id").asLong(), item.path("path").asText(),
                            item.path("isdir").asInt() == 1, item.path("size").asLong());
                    if (entry.directory()) {
                        pending.add(entry.path());
                    } else {
                        pageFiles.add(entry);
                    }
                }
                if (!pageFiles.isEmpty()) {
                    pageConsumer.accept(pageFiles);
                }
                if (list.size() < PAGE_SIZE) {
                    break;
                }
                start += PAGE_SIZE;
            }
        }
    }

    List<RemoteFile> listTree(String remoteDir) throws IOException {
        List<RemoteFile> files = new ArrayList<>(256);
        walkTree(remoteDir, files::addAll);
        return files;
    }

    String dlink(long fsId) throws IOException {
        Map<Long, String> links = dlinks(List.of(fsId));
        String link = links.get(fsId);
        if (link == null || link.isEmpty()) {
            throw new ApiException("获取 dlink 失败(fs_id=" + fsId + "), 可能没有下载权限");
        }
        return link;
    }

    /**
     * 批量获取直链（单次最多 {@value #MAX_BATCH_DLINK} 个 fs_id，超出自动分批）。
     *
     * @param fsIds 文件 fs_id 列表
     * @return fs_id 到可下载 dlink 的映射
     * @throws IOException 网络或接口异常
     */
    Map<Long, String> dlinks(List<Long> fsIds) throws IOException {
        if (fsIds == null || fsIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, String> result = new HashMap<>(fsIds.size() * 2);
        for (int from = 0; from < fsIds.size(); from += MAX_BATCH_DLINK) {
            int to = Math.min(fsIds.size(), from + MAX_BATCH_DLINK);
            fetchDlinkBatch(fsIds.subList(from, to), result);
        }
        return result;
    }

    private void fetchDlinkBatch(List<Long> batch, Map<Long, String> result) throws IOException {
        StringBuilder ids = new StringBuilder(batch.size() * 18 + 2);
        ids.append('[');
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) {
                ids.append(',');
            }
            ids.append(batch.get(i));
        }
        ids.append(']');
        String tokenSnapshot = accessToken;
        JsonNode json = api(xpanUrl + "/multimedia?method=filemetas&access_token={token}&fsids="
                + encode(ids.toString()) + "&dlink=1&extra=1");
        String currentToken = accessToken.isEmpty() ? tokenSnapshot : accessToken;
        JsonNode metas = json.has("list") ? json.path("list") : json.path("info");
        for (JsonNode meta : metas) {
            long fsId = meta.path("fs_id").asLong();
            String link = meta.path("dlink").asText();
            if (fsId != 0L && !link.isEmpty()) {
                result.put(fsId, appendAccessToken(link, currentToken));
            }
        }
    }

    private static String appendAccessToken(String link, String token) {
        if (link.contains("access_token=")) {
            return link;
        }
        char sep = link.contains("?") ? '&' : '?';
        return link + sep + "access_token=" + encode(token);
    }

    private JsonNode api(String urlTemplate) throws IOException {
        String usedToken = accessToken;
        JsonNode json = getJson(urlTemplate.replace("{token}", encode(usedToken)));
        int errno = json.path("errno").asInt();
        if (errno == 0) {
            return json;
        }
        if (errno == -6 || errno == 111) {
            log.warn("[BaiduPan-Api] access_token 失效(errno={}), 刷新后重试", errno);
            refreshIfNeeded(usedToken);
            json = getJson(urlTemplate.replace("{token}", encode(accessToken)));
            if (json.path("errno").asInt() == 0) {
                return json;
            }
        }
        throw new ApiException("接口错误 errno=" + errno + " " + json.path("errmsg").asText());
    }

    private JsonNode getJson(String url) throws IOException {
        for (int attempt = 1; ; attempt++) {
            HttpGet get = new HttpGet(url);
            get.setHeader("User-Agent", USER_AGENT);
            try (CloseableHttpResponse response = (CloseableHttpResponse) http.execute(get)) {
                int status = response.getCode();
                if (status == HTTP_TOO_MANY_REQUESTS || status >= HTTP_SERVER_ERROR) {
                    if (attempt < MAX_HTTP_RETRIES) {
                        log.warn("[BaiduPan-Http] 接口返回 HTTP {}, 第 {}/{} 次重试", status, attempt, MAX_HTTP_RETRIES);
                        sleep(BASE_RETRY_MILLIS * (1L << (attempt - 1)));
                        continue;
                    }
                    throw new IOException("接口返回 HTTP " + status);
                }
                if (status != HTTP_OK && status != HTTP_BAD_REQUEST) {
                    String body = response.getEntity() == null ? ""
                            : new String(response.getEntity().getContent().readNBytes(512), StandardCharsets.UTF_8);
                    throw new ApiException("接口异常 HTTP " + status + ": " + body);
                }
                return response.getEntity() == null
                        ? MAPPER.createObjectNode()
                        : MAPPER.readTree(response.getEntity().getContent());
            } catch (IOException e) {
                log.error("[BaiduPan-Http] 接口请求失败, 第 {}/{} 次重试", attempt, MAX_HTTP_RETRIES, e);
                if (attempt >= MAX_HTTP_RETRIES) {
                    throw e;
                }
                sleep(BASE_RETRY_MILLIS * (1L << (attempt - 1)));
            }
        }
    }

    private void refreshIfNeeded(String expiredToken) throws IOException {
        synchronized (refreshLock) {
            if (!accessToken.equals(expiredToken) && !accessToken.isEmpty()) {
                return;
            }
            refresh();
        }
    }

    private void refresh() throws IOException {
        synchronized (refreshLock) {
            if (refreshToken.isBlank()) {
                throw new ApiException("本地没有 refresh_token, 需要重新授权");
            }
            applyToken(getJson(oauthUrl + "/token?grant_type=refresh_token&refresh_token=" + encode(refreshToken)
                    + "&client_id=" + encode(apiKey) + "&client_secret=" + encode(secretKey)), refreshToken);
            monitor.notice("授权已续期");
        }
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
            if ("slow_down".equals(error)) {
                interval += 5L;
            } else if (!"authorization_pending".equals(error)) {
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
        Path temp = tokenFile.resolveSibling(tokenFile.getFileName() + ".tmp");
        Files.writeString(temp, MAPPER.writeValueAsString(cached));
        Files.move(temp, tokenFile, StandardCopyOption.REPLACE_EXISTING);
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
            log.error("[BaiduPan-Auth] 等待被中断", e);
            throw new ApiException("等待被中断");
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
