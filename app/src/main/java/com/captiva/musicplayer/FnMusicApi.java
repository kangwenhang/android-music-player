package com.captiva.musicplayer;

import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * 飞牛 NAS 音乐服务(FN Music)API 客户端
 *
 * 【已实测通过 huilong.k1483162508.fun:5666,版本 mediasrv 0.8.41】
 *
 * 接口前缀: {服务器地址}/music/api/v1
 *   ↑ 注意必须有 /v1。少了 /v1 会被 nginx 回落成前端 SPA 页面(返回 HTML)。
 *
 * 鉴权三步:
 *   1. 每个请求带 authx 头:nonce/timestamp/sign(sign = MD5)
 *   2. POST /user/password-login,{username, password=SHA256(明文), deviceId} -> userToken
 *   3. 后续请求带 Cookie: music-token=<userToken>
 *
 * 已知特性 / 坑:
 *   - 分页参数叫 size(offset 实测无效),size 可放大到 1000+ 一次取全量
 *   - 搜索参数是 q,不是 query
 *   - 实体 ID 参数是 实体名+大写 GUID:trackGUID / albumGUID
 *   - 歌词返回的是 LRC 文本,不是结构化数组
 *   - 封面参数是 coverId,路径是 /static/cover(不是 /static/cover/track)
 *   - HEAD 请求会被 nginx 兜底成 HTML,取媒体信息要用 GET + Range
 */
public class FnMusicApi implements MusicSourceApi {

    private static final String TAG = "FnMusicApi";

    /** 接口前缀(结尾无斜杠) */
    private static final String API_BASE = "/music/api/v1";
    /** 客户端内置签名盐值(与 FN Music 客户端一致) */
    private static final String SIGN_SALT = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh";
    private static final String USER_AGENT = "CaptivaMusic";
    private static final int CONNECT_TIMEOUT = 10000;
    private static final int READ_TIMEOUT = 15000;
    /** 单次拉取曲目上限(服务端无有效分页,靠放大量级一次取完) */
    private static final int MAX_PAGE_SIZE = 5000;
    /** 收藏列表分页大小(服务端对单页有上限,放大 size 也没用,必须翻页) */
    private static final int FAV_PAGE_SIZE = 200;
    /** 收藏列表最多翻多少页(防异常时死循环) */
    private static final int MAX_FAV_PAGES = 30;
    /** 中继模式手动跟随重定向的最大次数(飞牛中继会返回 302,需带 mode=relay 重发) */
    private static final int MAX_RELAY_REDIRECTS = 5;
    /** 登录失败后的重试冷却(毫秒):冷却期内不重复尝试,避免把请求打成风暴 */
    private static final long LOGIN_RETRY_COOLDOWN_MS = 5000L;

    private final String serverUrl;
    private final String username;
    private final String password;
    /** 设备标识,32 位十六进制(FN Music 用 crypto.randomUUID 去横线) */
    private final String deviceId;

    /** 登录令牌 */
    private String userToken;
    /** 上次尝试登录的时间戳(0 = 从未尝试) */
    private long lastLoginAttemptMs = 0;
    /** 本次请求刚遇到过 token 失效,用于重登后重试同一请求 */
    private volatile boolean tokenExpired = false;
    /** 【2026-10-04 v5.7.377】主线程触发登录后是否已排了后台补登录任务(防重复排) */
    private boolean mainThreadLoginKick = false;

    /** 最近一次失败原因(给设置页展示,避免只有一句"连接失败") */
    private volatile String lastError = null;

    /** 取最近一次失败原因;成功时为 null */
    public String getLastError() {
        return lastError;
    }

    /** 是否走飞牛中继(远程 FN ID 访问)。默认 false = 直连 NAS。开启后所有请求带 Cookie: mode=relay */
    private boolean relayMode = false;
    /** 外网访问码(NAS 开启访问码保护时填);为空表示不启用 */
    private String accessCode = null;

    /** 全量曲目缓存(offset 分页无效,故一次拉全后本地切片) */
    private List<MusicBean> allSongsCache = null;
    /** 全量专辑缓存 */
    private List<AlbumBean> allAlbumsCache = null;

    public FnMusicApi(String serverUrl, String username, String password) {
        // 用户经常忘写 http://,这里统一补全(只填 huilong.xxx.fun:5666 也能连)
        String base = TlsCompat.normalizeUrl(serverUrl);
        if (base != null && base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.serverUrl = base;
        this.username = username;
        this.password = password;
        this.deviceId = UUID.randomUUID().toString().replace("-", "");
    }

    /** 设置是否走飞牛中继(远程 FN ID 访问)。中继模式下所有请求带 Cookie: mode=relay */
    public void setRelayMode(boolean relayMode) {
        this.relayMode = relayMode;
    }

    /** 设置外网访问码(NAS 开启访问码保护时填);传 null/空表示不启用 */
    public void setAccessCode(String accessCode) {
        this.accessCode = accessCode;
    }

    // ==================== 工具:摘要 ====================

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            Log.e(TAG, "md5 failed", e);
            return "";
        }
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            Log.e(TAG, "sha256 failed", e);
            return "";
        }
    }

    // ==================== 工具:URL / 签名 ====================

    private String apiUrl(String endpoint) {
        return serverUrl + API_BASE + endpoint;
    }

    /** 把 query 拼成 "k=v&k=v"(按 key 排序,空格编码为 %20) */
    private String buildQuery(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        List<String> keys = new ArrayList<>(params.keySet());
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String k : keys) {
            String v = params.get(k);
            if (v == null) continue;
            if (!first) sb.append('&');
            sb.append(k).append('=').append(v.replace("+", "%20"));
            first = false;
        }
        return sb.toString();
    }

    /** 构造完整 URL(query 值需 URL 编码) */
    private String urlWithQuery(String endpoint, Map<String, String> params) {
        String url = apiUrl(endpoint);
        if (params == null || params.isEmpty()) {
            return url;
        }
        StringBuilder sb = new StringBuilder(url).append('?');
        boolean first = true;
        List<String> keys = new ArrayList<>(params.keySet());
        Collections.sort(keys);
        for (String k : keys) {
            String v = params.get(k);
            if (v == null) continue;
            if (!first) sb.append('&');
            sb.append(k).append('=').append(URLEncoder.encode(v));
            first = false;
        }
        return sb.toString();
    }

    /**
     * 构造 authx 头值
     * GET  : body 摘要 = MD5(排序后的 query 串)
     * POST : body 摘要 = MD5(JSON 串)
     */
    private String buildAuthx(String path, String canonicalBody) {
        String nonce = String.valueOf(new Random().nextInt(900000) + 100000);
        String timestamp = String.valueOf(System.currentTimeMillis());
        String raw = SIGN_SALT + "_" + path + "_" + nonce + "_" + timestamp
                + "_" + md5Hex(canonicalBody == null ? "" : canonicalBody) + "_";
        return "nonce=" + nonce + "&timestamp=" + timestamp + "&sign=" + md5Hex(raw);
    }

    // ==================== HTTP ====================

    /** GET 请求(Cookie + authx) */
    private String httpGet(String endpoint, Map<String, String> params) {
        String path = API_BASE + endpoint;
        String urlStr = urlWithQuery(endpoint, params);
        return httpGetByUrl(urlStr, path, buildQuery(params));
    }

    /** 统一注入鉴权头:authx + music-token cookie;中继模式追加 mode=relay;访问码追加 x-access-code */
    private void applyHeaders(HttpURLConnection conn, String signPath, String canonicalBody) {
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("authx", buildAuthx(signPath, canonicalBody));
        StringBuilder cookie = new StringBuilder();
        if (userToken != null) cookie.append("music-token=").append(userToken);
        if (relayMode) {
            if (cookie.length() > 0) cookie.append("; ");
            cookie.append("mode=relay");
        }
        if (cookie.length() > 0) conn.setRequestProperty("Cookie", cookie.toString());
        if (accessCode != null && !accessCode.isEmpty()) {
            conn.setRequestProperty("x-access-code", base64(accessCode));
            conn.setRequestProperty("x-access-source", "app");
        }
    }

    private static String base64(String s) {
        try {
            return android.util.Base64.encodeToString(s.getBytes("UTF-8"), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static String absoluteUrl(String base, String loc) {
        try {
            if (loc.startsWith("http://") || loc.startsWith("https://")) return loc;
            java.net.URL b = new java.net.URL(base);
            if (loc.startsWith("/")) return b.getProtocol() + "://" + b.getAuthority() + loc;
            String path = b.getPath();
            int slash = path.lastIndexOf('/');
            String dir = slash >= 0 ? path.substring(0, slash + 1) : "/";
            return b.getProtocol() + "://" + b.getAuthority() + dir + loc;
        } catch (Exception e) {
            return loc;
        }
    }

    /**
     * GET 请求(带死连接重试)。
     *
     * 【v6.4.3 为什么"经常连接不上但网络没问题"】fnOS 中继/服务端空闲几秒就 FIN
     * keep-alive 连接,而 4.2.2 的 libcore 连接池不感知,下一条请求复用死 socket
     * 直接抛异常 —— 实锤记录见 UpdateChecker.obtainTicket 注释(GET 偶尔可被
     * HttpEngine 自动重放,带体的 POST 无法重放直接 EOF)。首次失败时 finally 的
     * disconnect() 已把死连接丢弃,立刻重试一次拿到的必是新连接。TLS 握手失败与
     * HTTP 4xx/5xx 是确定性错误,不重试。
     */
    private String httpGetByUrl(String urlStr, String signPath, String canonicalBody) {
        boolean[] retryable = {true};
        String r = httpGetOnce(urlStr, signPath, canonicalBody, retryable);
        if (r == null && retryable[0]) {
            Log.i(TAG, "stale-connection retry (1/1): GET " + signPath);
            r = httpGetOnce(urlStr, signPath, canonicalBody, retryable);
        }
        return r;
    }

    private String httpGetOnce(String urlStr, String signPath, String canonicalBody,
                               boolean[] retryable) {
        String currentUrl = urlStr;
        for (int redirect = 0; redirect <= MAX_RELAY_REDIRECTS; redirect++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentUrl);
                conn = TlsCompat.open(url);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT);
                conn.setReadTimeout(READ_TIMEOUT);
                conn.setDoInput(true);
                // 中继模式需手动跟随重定向(重发 mode=relay cookie);直连保持默认自动跟随,行为不变
                if (relayMode) conn.setInstanceFollowRedirects(false);
                applyHeaders(conn, signPath, canonicalBody);
                int code = conn.getResponseCode();
                if (relayMode && isRedirect(code)) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null) break;
                    currentUrl = absoluteUrl(urlStr, loc);
                    continue;
                }
                if (code != 200) {
                    lastError = "GET " + signPath + " 返回 HTTP " + code;
                    Log.e(TAG, "GET " + signPath + " -> HTTP " + code);
                    retryable[0] = false;   // 服务端明确应答,重试无意义
                    return null;
                }
                InputStream is = conn.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                // 【2026-10-04 连接复用】读完先关流并置 conn=null,跳过 finally 的
                // disconnect(),让 keep-alive 连接归还连接池 —— 旧代码每次请求
                // disconnect() 直接掐掉底层 socket,车机上每个请求都要重做一次
                // TLS 握手,弱核上握手风暴把 CPU 打满(watchdog 实录 9 秒级卡顿)。
                closeQuietly(is);
                conn = null;
                return sb.toString();
            } catch (Exception e) {
                if (TlsCompat.isTlsError(e)) {
                    lastError = "TLS 握手失败(系统 SSL 版本过旧): " + currentUrl;
                    retryable[0] = false;   // 系统性握手问题,重试同样失败
                } else {
                    if (lastError == null) {
                        lastError = e.getClass().getSimpleName() + ": " + e.getMessage()
                                + " @ " + currentUrl;
                    }
                    retryable[0] = true;    // IO 类错误:多半是死连接,值得重试
                }
                Log.e(TAG, "GET failed: " + signPath, e);
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    /**
     * POST 请求(带死连接重试)。同 httpGetByUrl 的注释 —— 带体的 POST 在 4.2.2
     * 上无法被 HttpEngine 自动重放,踩到死连接直接 EOF,这里手动重试一次。
     */
    private String httpPost(String endpoint, JSONObject body) {
        boolean[] retryable = {true};
        String r = httpPostOnce(endpoint, body, retryable);
        if (r == null && retryable[0]) {
            Log.i(TAG, "stale-connection retry (1/1): POST " + endpoint);
            r = httpPostOnce(endpoint, body, retryable);
        }
        return r;
    }

    private String httpPostOnce(String endpoint, JSONObject body, boolean[] retryable) {
        String json = body.toString();
        String urlStr = apiUrl(endpoint);
        String currentUrl = urlStr;
        String currentBody = json;
        for (int redirect = 0; redirect <= MAX_RELAY_REDIRECTS; redirect++) {
            HttpURLConnection conn = null;
            OutputStream os = null;
            try {
                URL url = new URL(currentUrl);
                conn = TlsCompat.open(url);
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(CONNECT_TIMEOUT);
                conn.setReadTimeout(READ_TIMEOUT);
                conn.setDoInput(true);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                if (relayMode) conn.setInstanceFollowRedirects(false);
                applyHeaders(conn, API_BASE + endpoint, currentBody);
                os = conn.getOutputStream();
                os.write(currentBody.getBytes("UTF-8"));
                os.flush();

                int code = conn.getResponseCode();
                if (relayMode && isRedirect(code)) {
                    String loc = conn.getHeaderField("Location");
                    closeQuietly(os);
                    conn.disconnect();
                    if (loc == null) break;
                    currentUrl = absoluteUrl(urlStr, loc);
                    continue;
                }
                InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                if (is == null) {
                    lastError = "POST " + endpoint + " 返回 HTTP " + code;
                    Log.e(TAG, "POST " + endpoint + " -> HTTP " + code);
                    retryable[0] = false;   // 服务端明确应答,重试无意义
                    return null;
                }
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                // 【2026-10-04 连接复用】同 httpGetByUrl:成功读完不断开,归还连接池
                closeQuietly(is);
                conn = null;
                return sb.toString();
            } catch (Exception e) {
                if (TlsCompat.isTlsError(e)) {
                    lastError = "TLS 握手失败(系统 SSL 版本过旧): " + currentUrl;
                    retryable[0] = false;
                } else {
                    if (lastError == null) {
                        lastError = e.getClass().getSimpleName() + ": " + e.getMessage()
                                + " @ " + currentUrl;
                    }
                    retryable[0] = true;
                }
                Log.e(TAG, "POST failed: " + endpoint, e);
                return null;
            } finally {
                closeQuietly(os);
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    // ==================== 认证 ====================

    /**
     * 登录并缓存 userToken
     *
     * 【重要】这里刻意不用"一次失败就永久锁定"的写法:
     * 旧实现一旦置 loginFailed=true 就再也不尝试登录,之后所有请求都静默返回 null,
     * 同步会因此在中途"取到 0 首歌"而被误判成"已经取完",导致曲库只同步了一部分
     * (表现为总数偏少,如 815 首只同步出 233 首)。
     * 改为"失败后进入冷却期,冷却结束自动再次尝试",既不会静默失效也不会打成请求风暴。
     */
    private synchronized String ensureToken() {
        if (userToken != null) {
            return userToken;
        }
        // 【2026-10-04 v5.7.377 主线程网络保护】
        // 登录是同步 HTTP 请求(超时最长 10+15s)。实测车机上 token 失效时,
        // 主线程路径(MusicService.prepareAndPlay -> getAuthHeaders)会同步走登录,
        // 把主线程卡死 38 秒(watchdog 实录 04:46:54 卡顿 38547ms)。
        // 现在主线程一律不做网络登录:立即返回 null(调用方按"暂未登录"处理),
        // 同时排一个后台任务补登录 —— 后台登录成功后,下一次请求即可正常带 token。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!mainThreadLoginKick) {
                mainThreadLoginKick = true;
                Thread kick = new Thread(() -> {
                    try {
                        ensureToken(); // 后台线程:真正执行登录(受冷却期约束)
                    } finally {
                        mainThreadLoginKick = false;
                    }
                }, "fnapi-login-kick");
                kick.setPriority(Thread.MIN_PRIORITY);
                kick.start();
            }
            return null;
        }
        long now = System.currentTimeMillis();
        if (lastLoginAttemptMs != 0 && now - lastLoginAttemptMs < LOGIN_RETRY_COOLDOWN_MS) {
            return null; // 冷却中:本次先不尝试
        }
        lastLoginAttemptMs = now;
        lastError = null;
        try {
            JSONObject body = new JSONObject();
            body.put("username", username);
            // 关键:服务端存的是密码的 SHA256,不接收明文
            body.put("password", sha256Hex(password == null ? "" : password));
            body.put("deviceId", deviceId);

            String resp = httpPost("/user/password-login", body);
            if (resp == null) {
                if (lastError == null) lastError = "登录请求无响应(地址或网络不可达)";
                return null;
            }
            JSONObject root = new JSONObject(resp);
            if (root.optInt("code", -1) == 0) {
                JSONObject data = root.optJSONObject("data");
                if (data != null) {
                    String t = data.optString("userToken", null);
                    if (t != null && !t.isEmpty()) {
                        userToken = t;
                        lastError = null;
                        lastLoginAttemptMs = 0;
                        Log.d(TAG, "登录成功");
                        return userToken;
                    }
                }
                lastError = "登录应答缺少 userToken";
            } else {
                lastError = "登录被拒 code=" + root.optInt("code", -1)
                        + " " + root.optString("msg", root.optString("message", ""));
            }
            Log.e(TAG, "登录失败: " + resp);
        } catch (Exception e) {
            lastError = TlsCompat.isTlsError(e)
                    ? "TLS 握手失败(系统 SSL 版本过旧)"
                    : String.valueOf(e.getMessage());
            Log.e(TAG, "login failed", e);
        }
        return null;
    }

    @Override
    public boolean ping() {
        userToken = null;
        lastLoginAttemptMs = 0; // 手动测试连接:清掉冷却,立即重新登录
        lastError = null;
        return ensureToken() != null;
    }

    /**
     * 轻量心跳检测:发一个最小的真实网络请求(/user/me),让右上角状态反映真实连通性。
     *
     * 与 ping() 的区别:ping() 每次清空 token 强制重新登录(设置页"测试连接"需要),
     * 但 ServerStatusMonitor 每分钟心跳若也这么做,就是"登录风暴"——
     * 中继链路上每 60 秒一次完整 TLS 握手 + POST,既慢又占资源,还会造成界面卡顿。
     *
     * 这里:ensureToken() 有 token 时直接复用(不重新登录),只发一个轻量 GET。
     * 用底层 httpGet 而非 requestJsonGet —— 后者在 token 失效时会自动重登,
     * 心跳里不需要重复做这件事(业务请求的 tokenExpired 分支会兜底),
     * 心跳只如实报告"这次请求通不通"。
     */
    @Override
    public boolean pingLight() {
        if (ensureToken() == null) {
            return false;
        }
        try {
            String resp = httpGet("/user/me", null);
            if (resp == null) {
                return false;   // 网络不通/超时 → 状态变 RETRYING,右上角如实显示
            }
            JSONObject root = new JSONObject(resp);
            int code = root.optInt("code", -1);
            if (code == 0) {
                return true;
            }
            // token 失效(99999/120001):清掉让下次业务请求重登;本次如实报离线
            if (code == 99999 || code == 120001) {
                Log.w(TAG, "pingLight token 失效 code=" + code + ",清 token 待重登");
                userToken = null;
                lastLoginAttemptMs = 0;
            }
            return false;
        } catch (Exception e) {
            Log.w(TAG, "pingLight failed: " + e.getMessage());
            return false;
        }
    }

    @Override
    public String getSourceType() {
        return MusicSourceFactory.TYPE_FNMUSIC;
    }

    @Override
    public String getSourceName() {
        return "飞牛音乐";
    }

    /**
     * 媒体资源鉴权头
     * 实测:URL 上带 token= 参数无效(401),必须用 Authorization 头传裸 token
     * (注意不是 "Bearer xxx",带 Bearer 前缀会被拒)
     */
    @Override
    public Map<String, String> getAuthHeaders() {
        if (ensureToken() == null) {
            return null;
        }
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", userToken);
        if (relayMode) {
            h.put("Cookie", "mode=relay; music-token=" + userToken);
        }
        if (accessCode != null && !accessCode.isEmpty()) {
            h.put("x-access-code", base64(accessCode));
            h.put("x-access-source", "app");
        }
        return h;
    }

    // ==================== 响应解析 ====================

    /**
     * GET 请求并解析出 data。
     *
     * 遇到 token 失效(错误码 99999 / 120001)时会立即重新登录并重试一次。
     * 旧实现只是把 token 清掉、这次请求直接返回 null,而调用方(同步)会把它
     * 理解成"这个专辑没有歌" —— 一次 token 失效就能悄悄吃掉一批歌曲。
     */
    private JSONObject requestJsonGet(String endpoint, Map<String, String> params) {
        tokenExpired = false;
        JSONObject data = requestJsonGetOnce(endpoint, params);
        if (data == null && tokenExpired) {
            Log.w(TAG, endpoint + " token 失效,重新登录后重试一次");
            tokenExpired = false;
            userToken = null;
            lastLoginAttemptMs = 0; // 清掉登录冷却,立即重登
            data = requestJsonGetOnce(endpoint, params);
        }
        return data;
    }

    /** 单次 GET + 解析(不含 token 失效重试) */
    private JSONObject requestJsonGetOnce(String endpoint, Map<String, String> params) {
        if (ensureToken() == null) {
            return null;
        }
        String resp = httpGet(endpoint, params);
        if (resp == null) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(resp);
            int code = root.optInt("code", -1);
            if (code != 0) {
                Log.w(TAG, endpoint + " code=" + code + " msg=" + root.optString("msg"));
                // token 失效:标记出来让上层重登后重试,并清掉缓存 token
                if (code == 99999 || code == 120001) {
                    tokenExpired = true;
                    userToken = null;
                }
                return null;
            }
            return root.optJSONObject("data");
        } catch (Exception e) {
            Log.e(TAG, "解析失败: " + endpoint, e);
            return null;
        }
    }

    private static LinkedHashMap<String, String> map(String... kv) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    // ==================== 曲目解析 ====================

    private MusicBean parseTrack(JSONObject s) {
        if (s == null) return null;
        MusicBean bean = new MusicBean();
        bean.setNetwork(true);

        String guid = s.optString("guid", "");
        bean.setStreamId(guid);
        bean.setTitle(s.optString("title", ""));

        // 艺术家:数组,多个用 、 连接
        JSONArray artists = s.optJSONArray("artists");
        StringBuilder artistSb = new StringBuilder();
        if (artists != null) {
            for (int i = 0; i < artists.length(); i++) {
                JSONObject a = artists.optJSONObject(i);
                String n = a != null ? a.optString("name", "") : "";
                if (!n.isEmpty()) {
                    if (artistSb.length() > 0) artistSb.append("、");
                    artistSb.append(n);
                }
            }
        }
        bean.setArtist(artistSb.length() > 0 ? artistSb.toString() : "未知艺术家");

        JSONObject album = s.optJSONObject("album");
        bean.setAlbum(album != null ? album.optString("name", "") : "");

        // duration 单位就是毫秒
        bean.setDuration(s.optLong("duration", 0));

        // 封面:优先自己的 coverId,没有就用专辑的
        String cover = s.optString("coverId", "");
        if (cover.isEmpty() && album != null) {
            cover = album.optString("coverId", "");
        }
        bean.setCoverArtId(cover);

        JSONObject spec = s.optJSONObject("audioSpec");
        if (spec != null) {
            String codec = spec.optString("codec", "");
            if (!codec.isEmpty()) {
                bean.setLocalSuffix(codec);
            }
            int bitrate = spec.optInt("bitrate", 0);
            if (bitrate > 0) {
                bean.setBitRate(bitrate / 1000); // 服务端是 bps,项目用 kbps
            }
        }

        bean.setStreamUrl(getStreamUrl(guid));
        return bean;
    }

    private List<MusicBean> parseTrackList(JSONArray arr) {
        List<MusicBean> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            MusicBean b = parseTrack(arr.optJSONObject(i));
            if (b != null && !b.getStreamId().isEmpty()) {
                list.add(b);
            }
        }
        return list;
    }

    // ==================== 专辑解析 ====================

    private AlbumBean parseAlbum(JSONObject a) {
        if (a == null) return null;
        AlbumBean bean = new AlbumBean();
        bean.setId(a.optString("guid", ""));
        bean.setName(a.optString("name", ""));
        JSONArray artists = a.optJSONArray("artists");
        StringBuilder sb = new StringBuilder();
        if (artists != null) {
            for (int i = 0; i < artists.length(); i++) {
                JSONObject ar = artists.optJSONObject(i);
                String n = ar != null ? ar.optString("name", "") : "";
                if (!n.isEmpty()) {
                    if (sb.length() > 0) sb.append("、");
                    sb.append(n);
                }
            }
        }
        bean.setArtist(sb.length() > 0 ? sb.toString() : "未知艺术家");
        bean.setCoverArtId(a.optString("coverId", ""));
        bean.setSongCount(a.optInt("trackCount", 0));
        bean.setDuration(a.optLong("duration", 0));
        return bean;
    }

    private List<AlbumBean> parseAlbumList(JSONArray arr) {
        List<AlbumBean> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            AlbumBean b = parseAlbum(arr.optJSONObject(i));
            if (b != null && !b.getId().isEmpty()) {
                list.add(b);
            }
        }
        return list;
    }

    // ==================== MusicSourceApi 实现 ====================

    @Override
    public List<AlbumBean> getAlbumList(String type, int count) {
        return getAlbumList(type, count, 0);
    }

    @Override
    public List<AlbumBean> getAlbumList(String type, int size, int offset) {
        List<AlbumBean> all = getAllAlbumsInternal(false);
        if (all == null) return new ArrayList<>();
        if (offset >= all.size()) return new ArrayList<>();
        int end = Math.min(all.size(), offset + Math.max(size, 1));
        return new ArrayList<>(all.subList(offset, end));
    }

    @Override
    public List<AlbumBean> getAllAlbums() {
        List<AlbumBean> all = getAllAlbumsInternal(true);
        return all == null ? new ArrayList<AlbumBean>() : all;
    }

    /** 拉取全部专辑(服务端分页无效,故一次拉全) */
    private synchronized List<AlbumBean> getAllAlbumsInternal(boolean force) {
        if (allAlbumsCache != null && !force) {
            return allAlbumsCache;
        }
        JSONObject data = requestJsonGet("/album/list", map("size", String.valueOf(MAX_PAGE_SIZE)));
        if (data == null) {
            return allAlbumsCache;
        }
        List<AlbumBean> list = parseAlbumList(data.optJSONArray("list"));
        Log.d(TAG, "album/list: " + list.size() + " 张 / total=" + data.optInt("total", -1));
        allAlbumsCache = list;
        return list;
    }

    @Override
    public List<MusicBean> getAlbum(String albumId) {
        List<MusicBean> list = new ArrayList<>();
        if (albumId == null || albumId.isEmpty()) return list;
        JSONObject data = requestJsonGet("/track/album-detail/list",
                map("albumGUID", albumId, "size", String.valueOf(MAX_PAGE_SIZE)));
        if (data == null) return list;
        list = parseTrackList(data.optJSONArray("list"));
        return list;
    }

    @Override
    public List<MusicBean> getSongsByAlbumPage(int albumOffset, int albumCount) {
        List<MusicBean> result = new ArrayList<>();
        List<AlbumBean> all = getAllAlbumsInternal(false);
        if (all == null || albumOffset >= all.size()) return result;
        int end = Math.min(all.size(), albumOffset + albumCount);
        for (int i = albumOffset; i < end; i++) {
            List<MusicBean> songs = getAlbum(all.get(i).getId());
            if (songs != null && !songs.isEmpty()) {
                result.addAll(songs);
            }
        }
        Log.d(TAG, "getSongsByAlbumPage: albums[" + albumOffset + "," + end + ") -> " + result.size() + " 首");
        return result;
    }

    @Override
    public List<MusicBean> getSongsPage(int offset, int count) {
        List<MusicBean> all = getAllSongsInternal();
        if (all == null) return new ArrayList<>();
        if (offset >= all.size()) return new ArrayList<>();
        int end = Math.min(all.size(), offset + count);
        return new ArrayList<>(all.subList(offset, end));
    }

    @Override
    public List<MusicBean> getAllSongs() {
        List<MusicBean> all = getAllSongsInternal();
        return all == null ? new ArrayList<MusicBean>() : new ArrayList<>(all);
    }

    /** 拉取全部曲目(服务端 offset 无效,直接放大 size 一次取完) */
    private synchronized List<MusicBean> getAllSongsInternal() {
        if (allSongsCache != null) return allSongsCache;
        // 先取总量
        JSONObject probe = requestJsonGet("/track/list", map("size", "1"));
        int total = probe != null ? probe.optInt("total", -1) : -1;
        int size = (total > 0) ? Math.min(total, MAX_PAGE_SIZE) : MAX_PAGE_SIZE;
        JSONObject data = requestJsonGet("/track/list", map("size", String.valueOf(Math.max(size, 500))));
        if (data == null) return null;
        allSongsCache = parseTrackList(data.optJSONArray("list"));
        Log.d(TAG, "track/list: " + allSongsCache.size() + " 首 / total=" + total);
        return allSongsCache;
    }

    @Override
    public List<MusicBean> search(String query, int count) {
        List<MusicBean> list = new ArrayList<>();
        if (query == null || query.isEmpty()) return list;
        JSONObject data = requestJsonGet("/search/track",
                map("q", query, "size", String.valueOf(Math.max(count, 1))));
        if (data == null) return list;
        return parseTrackList(data.optJSONArray("list"));
    }

    @Override
    public List<MusicBean> getRandomSongs(int count) {
        List<MusicBean> all = getAllSongsInternal();
        List<MusicBean> list = new ArrayList<>();
        if (all == null || all.isEmpty()) return list;
        List<MusicBean> pool = new ArrayList<>(all);
        Collections.shuffle(pool);
        for (int i = 0; i < Math.min(count, pool.size()); i++) {
            list.add(pool.get(i));
        }
        return list;
    }

    /**
     * 收藏列表:带翻页地取全。
     *
     * 为什么不再"一次放大 size 取完":实测云端收藏 61 首只拿到 50 首,
     * 说明服务端对单页有上限(size 再大也不给更多)。于是改成翻页。
     *
     * 飞牛的 offset 历史上实测无效(每次都返回同一批),所以这里靠 streamId 去重,
     * 并检测"本页没有任何新增"就立即终止 —— offset 有效时能翻页取全,
     * offset 被忽略时也不会死循环(最多白花一次请求)。
     */
    @Override
    public List<MusicBean> getStarredSongs() {
        List<MusicBean> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // 【2026-10-11 修复"断网重启后收藏快照被清空"】
        // 原实现:第 0 页请求失败(data==null)就 break,最后 return all(空列表)。
        // 上层 loadCloudFavorites 把"空列表"当成服务器权威的"0 首收藏",
        // 于是 FavoriteStore.save(0 首) 把离线快照覆盖掉 —— 断网重启一次,
        // 辛苦攒的收藏歌单快照就没了(实测:71 首 → 0 首)。
        // 现在:网络失败必须返回 null(与"服务器明确说没收藏"区分开):
        // - 第 0 页就失败:一个字节数据都没拿到,无从判断服务器状态 → null
        // - 中途页失败且还没取够 total:结果不完整,不能拿半截数据覆盖完整快照 → null
        int total = -1;
        boolean networkFail = false;
        for (int page = 0; page < MAX_FAV_PAGES; page++) {
            JSONObject data = requestJsonGet("/favorite-track/list",
                    map("size", String.valueOf(FAV_PAGE_SIZE),
                            "offset", String.valueOf(page * FAV_PAGE_SIZE)));
            if (data == null) {
                DownloadDiag.log("云端收藏第 " + page + " 页: 请求无响应(网络/鉴权)");
                if (page == 0 || (total > 0 && all.size() < total)) {
                    networkFail = true;
                }
                break;
            }
            total = data.optInt("total", -1);
            JSONArray arr = data.optJSONArray("list");
            if (arr == null || arr.length() == 0) {
                DownloadDiag.log("云端收藏第 " + page + " 页: list 为空, total=" + total);
                break;
            }
            List<MusicBean> pageList = parseTrackList(arr);
            int added = 0;
            for (MusicBean b : pageList) {
                String sid = (b != null) ? b.getStreamId() : null;
                if (sid == null || sid.isEmpty()) continue;
                if (seen.add(sid)) {
                    all.add(b);
                    added++;
                }
            }
            DownloadDiag.log("云端收藏第 " + page + " 页: 返回 " + pageList.size()
                    + " 条, 新增 " + added + " 条, 累计 " + all.size()
                    + " 条, 服务端 total=" + total);
            if (total > 0 && all.size() >= total) break;   // 已取够
            if (added == 0) break;                          // offset 无效,全是重复 → 停
            if (pageList.size() < FAV_PAGE_SIZE) break;     // 最后一页
        }
        DownloadDiag.log("云端收藏取完: " + all.size() + " 首"
                + (networkFail ? " (网络失败,按 null 处理)" : ""));
        return networkFail ? null : all;
    }

    @Override
    public boolean starSong(String songId) {
        return setFavorite(songId, true);
    }

    @Override
    public boolean unstarSong(String songId) {
        return setFavorite(songId, false);
    }

    /**
     * 飞牛收藏 / 取消收藏。
     *
     * 端点说明:飞牛的收藏**读**接口是 /favorite-track/list(已在用),但写接口没有公开文档,
     * 命名风格不明。这里按同一前缀列出最可能的几个候选依次尝试,一个成功即止。
     * 全部失败时返回 false —— 调用方仍会保留本地收藏,不影响本机使用,
     * 失败详情写进 download_debug.log,拿到日志后就能把正确端点固定下来。
     *
     * 为什么加"记住成功端点"(FAV_ADD_EP / FAV_REMOVE_EP):
     * 候选是逐个**同步 HTTP** 试的,单次超时是 connect 10s + read 15s。
     * 若每次收藏都要从第一个候选开始试探,最坏一次要花 3×25s —— 后台线程虽然不卡 UI,
     * 但用户连点几次就会堆起一串线程,且失败/成功的反馈全都要等这么久。
     * 第一次成功后把端点记下来(进程内),之后每次只发一个请求。
     */
    private static volatile String FAV_ADD_EP = null;
    private static volatile String FAV_REMOVE_EP = null;

    private boolean setFavorite(String songId, boolean add) {
        if (songId == null || songId.isEmpty()) return false;
        if (ensureToken() == null) {
            DownloadDiag.log("飞牛收藏失败: token 为空(登录态失效)");
            return false;
        }
        String[] candidates = add
                ? new String[]{"/favorite-track/add", "/favorite-track/save", "/favorite-track/create"}
                : new String[]{"/favorite-track/remove", "/favorite-track/delete", "/favorite-track/cancel"};
        // 已经探到过的端点排在最前面(只发一次请求)
        String remembered = add ? FAV_ADD_EP : FAV_REMOVE_EP;
        if (remembered != null) {
            candidates = new String[]{remembered};
        }
        for (String ep : candidates) {
            long t0 = System.currentTimeMillis();
            try {
                JSONObject body = new JSONObject();
                body.put("trackGUID", songId);
                String resp = httpPost(ep, body);
                if (resp == null) continue;
                JSONObject root = new JSONObject(resp);
                int code = root.optInt("code", -1);
                if (code == 0) {
                    if (add) FAV_ADD_EP = ep; else FAV_REMOVE_EP = ep;
                    DownloadDiag.log("飞牛收藏" + (add ? "成功" : "已取消")
                            + " 端点=" + ep + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
                    return true;
                }
                DownloadDiag.log("飞牛收藏端点 " + ep + " 返回 code=" + code
                        + " msg=" + root.optString("msg")
                        + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
            } catch (Exception e) {
                DownloadDiag.logError("飞牛收藏端点异常 " + ep
                        + " 耗时=" + (System.currentTimeMillis() - t0) + "ms", e);
            }
        }
        DownloadDiag.log("飞牛收藏失败: 候选端点均不可用 songId=" + songId + " add=" + add);
        return false;
    }

    @Override
    public List<LrcEntry> getLyricsBySongId(String songId) {
        List<LrcEntry> empty = new ArrayList<>();
        if (songId == null || songId.isEmpty()) return empty;
        JSONObject data = requestJsonGet("/lyric/list", map("trackGUID", songId));
        if (data == null) return empty;
        JSONArray arr = data.optJSONArray("list");
        if (arr == null || arr.length() == 0) return empty;
        // 服务端返回 LRC 纯文本(content 字段),交给项目自带的解析器
        JSONObject first = arr.optJSONObject(0);
        String content = first != null ? first.optString("content", "") : "";
        if (content.isEmpty()) return empty;
        List<LrcEntry> parsed = LrcParser.parseLrcText(content);
        return parsed != null ? parsed : empty;
    }

    @Override
    public String getLyrics(String artist, String title) {
        // 飞牛按 trackGUID 取歌词,没有按 艺术家+标题 的端点
        return null;
    }

    // ==================== URL / 下载 ====================

    @Override
    public String getCoverArtUrl(String coverArtId, int size) {
        if (coverArtId == null || coverArtId.isEmpty()) return null;
        String url = apiUrl("/static/cover") + "?coverId=" + URLEncoder.encode(coverArtId);
        if (size > 0) {
            url = url + "&size=" + size;
        }
        return url;
    }

    @Override
    public String getStreamUrl(String songId) {
        if (songId == null || songId.isEmpty()) return null;
        return apiUrl("/track/stream") + "?guid=" + URLEncoder.encode(songId);
    }

    @Override
    public long downloadFile(String songId, File destFile) {
        return downloadFile(songId, destFile, null);
    }

    @Override
    public long downloadFile(String songId, File destFile,
                             MusicSourceApi.DownloadProgressListener listener) {
        return downloadFile(songId, destFile, listener, 0L);
    }

    /**
     * 带限速档位的下载(覆写 MusicSourceApi 的 default 4 参版本)。
     * throttleBps&gt;0 时按 字节/秒 限速 —— 当前播放的歌走优先档(400KB/s),
     * 预缓存走后台档(100KB/s),正式版 0 = 不限速;
     * 手动全量同步走 2/3 参数重载,不受限速影响。
     */
    @Override
    public long downloadFile(String songId, File destFile,
                             MusicSourceApi.DownloadProgressListener listener,
                             long throttleBps) {
        if (songId == null || songId.isEmpty() || destFile == null) return -1;
        if (ensureToken() == null) {
            DownloadDiag.log("飞牛下载失败: ensureToken() 为空(登录态失效,"
                    + " 通常是 token 过期或服务器地址解析失败) songId=" + songId);
            return -1;
        }
        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();

        HttpURLConnection conn = null;
        InputStream is = null;
        FileOutputStream fos = null;
        File partFile = null;
        String urlStr = null;
        boolean pooled = false;   // 成功读完响应=true:finally 不断开,连接归还 keep-alive 池
        try {
            urlStr = getStreamUrl(songId);
            DownloadDiag.log("下载请求: " + DownloadDiag.safeUrl(urlStr)
                    + " -> " + destFile.getAbsolutePath()
                    + " relayMode=" + relayMode);
            URL url = new URL(urlStr);
            conn = TlsCompat.open(url);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(60000);
            conn.setDoInput(true);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("authx", buildAuthx(API_BASE + "/track/stream", "guid=" + songId));
            String cookie = "music-token=" + userToken;
            if (relayMode) cookie = "mode=relay; " + cookie;
            conn.setRequestProperty("Cookie", cookie);
            if (accessCode != null && !accessCode.isEmpty()) {
                conn.setRequestProperty("x-access-code", base64(accessCode));
                conn.setRequestProperty("x-access-source", "app");
            }

            int code = conn.getResponseCode();
            if (code != 200) {
                Log.e(TAG, "download failed: HTTP " + code);
                DownloadDiag.log("下载失败: HTTP " + code
                        + " url=" + DownloadDiag.safeUrl(urlStr) + " songId=" + songId
                        + " relayMode=" + relayMode
                        + " (401/403=token 或鉴权头不对,404=guid 不对,"
                        + " 302 未带 mode=relay Cookie 时中继链路会失败)");
                return -1;
            }
            // 兼容 API 17(车机 4.2.2):getContentLengthLong() 是 API 19 才有的方法,
            // 低版本运行时抛 NoSuchMethodError —— 它是 Error,catch(Exception) 接不住,
            // 会导致下载线程静默死亡(表现为"autoCacheSong 开始"后再无任何 成功/失败 日志)。
            long contentLength;
            if (android.os.Build.VERSION.SDK_INT >= 19) {
                contentLength = conn.getContentLengthLong();
            } else {
                contentLength = conn.getContentLength(); // int 版,API 1 就有;mp3 远小于 2GB 够用
            }
            is = conn.getInputStream();
            // 一律写 .part 临时文件、完成后 rename:任何时刻"最终路径"要么不存在要么完整,
            // 防止半截文件被 promoteToLocalIfCached 的 exists/length 检查误判为已缓存
            // (与 LocalStreamProxy / 自动缓存同一一致性约定)。
            partFile = new File(destFile.getParentFile(), destFile.getName() + ".part");
            fos = new FileOutputStream(partFile);
            final long throttleStart = System.currentTimeMillis();
            byte[] buf = new byte[8192];
            int len;
            long total = 0;
            while ((len = is.read(buf)) != -1) {
                fos.write(buf, 0, len);
                total += len;
                if (throttleBps > 0) {
                    // 限速:按"本次已写字节 ÷ 速率"与实际耗时之差 sleep;单次最多睡 400ms,
                    // 保证取消/中断仍有响应
                    long want = total * 1000 / throttleBps;
                    long elapsed = System.currentTimeMillis() - throttleStart;
                    if (want > elapsed) {
                        try {
                            Thread.sleep(Math.min(want - elapsed, 400));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                if (listener != null) {
                    listener.onProgress(total, contentLength);
                }
            }
            fos.flush();
            // ★ 必须先关写句柄再 rename:FUSE(/storage/emulated)上 rename 一个
            // 仍打开写的文件会失败(实测 2026-10-03)。finally 里的 closeQuietly(fos)
            // 对 null 安全。
            fos.close();
            fos = null;
            // 落位:.part → 最终文件;promote 内部 rename 失败自动退化为 复制+删除
            // (serve 线程持有 .part 读句柄等场景,FUSE rename 不可靠)
            if (!LocalStreamProxy.promote(partFile, destFile)) {
                throw new java.io.IOException(
                        "缓存落位失败: " + destFile.getAbsolutePath());
            }
            pooled = true;   // 读到 EOF:连接可复用(见 finally)
            return total;
        } catch (Throwable e) {
            // 注意:必须接 Throwable 而非 Exception —— NoSuchMethodError 这类 Error
            // 曾让下载线程静默死亡(日志里"下载请求"之后再无任何输出,根因排查 2026-10-03)
            Log.e(TAG, "downloadFile failed: " + songId, e);
            DownloadDiag.logError("下载异常: url=" + DownloadDiag.safeUrl(urlStr)
                    + " songId=" + songId + " relayMode=" + relayMode
                    + " 目标=" + destFile.getAbsolutePath(), e);
            if (destFile.exists()) destFile.delete();
            if (partFile != null && partFile.exists()) partFile.delete();
            return -1;
        } finally {
            closeQuietly(fos);
            closeQuietly(is);
            if (conn != null) {
                // 【连接复用】成功读完整个响应时不断开:closeQuietly(is) 已把流关掉,
                // 底层 keep-alive socket 归还连接池,下次同主机请求免 TLS 握手。
                // 失败路径仍 disconnect():半途而废的连接不复用。
                if (!pooled) conn.disconnect();
            }
        }
    }

    /** 缓存失效(曲目库变更、切换用户时调用) */
    public void clearCache() {
        allSongsCache = null;
        allAlbumsCache = null;
    }

    private void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }
}
