package com.getjobs.worker.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.SameSiteAttribute;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Playwright 启动与 Cookie 处理的公共工具。
 *
 * <p>原先这些逻辑只存在于 {@code PlaywrightManager} 中。猎聘拆成独立浏览器会话后，
 * 两套会话必须使用完全一致的反检测参数和 driver 查找规则，否则某一边会悄悄退回
 * 官方 driver、被平台识别，或者启动参数不一致导致行为难以复现。这里统一收敛。</p>
 */
public final class PlaywrightRuntime {

    private static final Logger log = LoggerFactory.getLogger(PlaywrightRuntime.class);

    private PlaywrightRuntime() {
    }

    /**
     * 创建 Playwright 实例，并确保使用 patchright driver 和本机 node。
     */
    public static Playwright createPlaywright() {
        if (System.getProperty("playwright.cli.dir") == null) {
            Path driverDir = locatePatchrightDriver();
            if (driverDir != null) {
                System.setProperty("playwright.cli.dir", driverDir.toString());
            } else {
                log.warn("未找到 patchright driver，将退回官方 driver-bundle（反检测能力大幅下降）。"
                        + "请先执行: gradlew installPatchrightDriver");
            }
        }

        Map<String, String> env = new HashMap<>();
        // patchright driver 目录里没有 node，得用本机的
        if (System.getProperty("playwright.cli.dir") != null && System.getenv("PLAYWRIGHT_NODEJS_PATH") == null) {
            String nodePath = locateNodeExecutable();
            if (nodePath != null) {
                env.put("PLAYWRIGHT_NODEJS_PATH", nodePath);
                log.info("使用本机 node: {}", nodePath);
            } else {
                log.warn("PATH 里没找到 node，patchright driver 可能起不来，请先安装 Node.js");
            }
        }

        return env.isEmpty()
                ? Playwright.create()
                : Playwright.create(new Playwright.CreateOptions().setEnv(env));
    }

    /**
     * 启动带持久化用户目录的真实 Chrome。
     *
     * <p>参数必须与 Boss 会话保持一致：有头、真实 Chrome、sandbox、禁止代理、
     * 关闭自动化特征。不要为了“多开省内存”改成 headless，无头模式很容易被平台识别。</p>
     */
    public static BrowserContext launchPersistentContext(Playwright playwright, Path userDataDir) {
        return playwright.chromium().launchPersistentContext(userDataDir,
                new BrowserType.LaunchPersistentContextOptions()
                        .setChannel("chrome")   // 用本机真实 Chrome，而不是 Chromium
                        .setHeadless(false)     // 无头必被检测
                        .setSlowMo(50)          // 放慢操作速度，便于调试
                        .setViewportSize(null)  // 不锁视口，用窗口实际大小
                        .setChromiumSandbox(true) // 不加 --no-sandbox：它本身就是自动化特征
                        .setArgs(List.of(
                                "--start-maximized",
                                // Patchright 会加 --disable-blink-features=AutomationControlled，
                                // Chrome 因此弹"不受支持的命令行标记"黄条，用 --test-type 抑制
                                "--test-type",
                                // 上次非正常退出（IDEA 停止按钮、崩溃、kill）后，Chrome 会弹
                                // "要恢复页面吗？"模态框。那个框会挂起所有 CDP 页面操作，
                                // 表现为 navigate 永远不返回、连超时都不触发，整个初始化焊死。
                                "--disable-session-crashed-bubble",
                                "--hide-crash-restore-bubble",
                                "--no-first-run",
                                "--no-default-browser-check",
                                // 强制直连，不走系统代理（代理出口 IP 更容易被风控标记）
                                "--no-proxy-server",
                                "--proxy-bypass-list=*",
                                // 把 navigator.webdriver 压成 false。
                                // patchright 的 driver 会自动加这个标志，但它的超时机制是坏的
                                // （navigate/isVisible/waitForLoadState 的 timeout 全部失效，
                                // 会把线程无限期挂死）；用官方 driver 就得自己加。
                                "--disable-blink-features=AutomationControlled"
                        )));
    }

    /**
     * 把持久化 profile 里的"上次崩溃退出"标记改回正常，避免下次启动弹恢复页面的模态框。
     */
    public static void sanitizeProfileExitState(Path userDataDir) {
        Path preferences = userDataDir.resolve("Default").resolve("Preferences");
        if (!Files.isRegularFile(preferences)) {
            return;
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(preferences.toFile());
            if (!(root instanceof ObjectNode rootNode)) {
                return;
            }
            JsonNode profile = rootNode.get("profile");
            if (!(profile instanceof ObjectNode profileNode)) {
                return;
            }
            String exitType = profileNode.path("exit_type").asText("");
            boolean exitedCleanly = profileNode.path("exited_cleanly").asBoolean(true);
            if ("Normal".equals(exitType) && exitedCleanly) {
                return;
            }
            profileNode.put("exit_type", "Normal");
            profileNode.put("exited_cleanly", true);
            mapper.writeValue(preferences.toFile(), rootNode);
            log.info("已清除浏览器 profile 的崩溃退出标记（原 exit_type={}），避免弹出\"要恢复页面吗？\"", exitType);
        } catch (Exception e) {
            log.warn("清理 profile 退出状态失败（不影响启动）: {}", e.getMessage());
        }
    }

    /**
     * 从数据库里的 JSON 字符串解析 Cookie 列表。
     */
    public static List<Cookie> parseCookies(String cookieJson) {
        List<Cookie> cookies = new ArrayList<>();
        if (cookieJson == null || cookieJson.isBlank()) {
            return cookies;
        }

        try {
            ObjectMapper objectMapper = new ObjectMapper();
            JsonNode jsonArray = objectMapper.readTree(cookieJson);
            for (JsonNode node : jsonArray) {
                Cookie cookie = new Cookie(
                        node.get("name").asText(),
                        node.get("value").asText()
                );

                if (node.has("domain") && !node.get("domain").isNull()) {
                    cookie.domain = node.get("domain").asText();
                }
                if (node.has("path") && !node.get("path").isNull()) {
                    cookie.path = node.get("path").asText();
                }
                if (node.has("expires") && !node.get("expires").isNull()) {
                    cookie.expires = node.get("expires").asDouble();
                }
                if (node.has("httpOnly") && !node.get("httpOnly").isNull()) {
                    cookie.httpOnly = node.get("httpOnly").asBoolean();
                }
                if (node.has("secure") && !node.get("secure").isNull()) {
                    cookie.secure = node.get("secure").asBoolean();
                }
                if (node.has("sameSite") && !node.get("sameSite").isNull()) {
                    String sameSite = node.get("sameSite").asText();
                    if (sameSite != null && !sameSite.isEmpty()) {
                        cookie.sameSite = SameSiteAttribute.valueOf(sameSite.toUpperCase(Locale.ROOT));
                    }
                }

                cookies.add(cookie);
            }
            log.debug("成功解析Cookie，共 {} 条", cookies.size());
        } catch (Exception e) {
            log.error("解析Cookie JSON失败: {}", e.getMessage(), e);
        }
        return cookies;
    }

    /**
     * 只保留属于指定域名（含子域名）的 Cookie。
     */
    public static List<Cookie> filterCookiesByDomain(List<Cookie> cookies, String domainSuffix) {
        if (cookies == null || cookies.isEmpty()) {
            return new ArrayList<>();
        }

        String suffix = domainSuffix == null ? "" : domainSuffix.toLowerCase(Locale.ROOT);
        List<Cookie> filtered = new ArrayList<>();
        for (Cookie cookie : cookies) {
            if (cookie == null || cookie.domain == null || cookie.domain.isBlank()) {
                continue;
            }
            String domain = cookie.domain.toLowerCase(Locale.ROOT);
            if (domain.equals(suffix) || domain.endsWith("." + suffix)) {
                filtered.add(cookie);
            }
        }
        return filtered;
    }

    /**
     * 找 patchright driver 目录，判定标准是里面有 package/cli.js。
     */
    private static Path locatePatchrightDriver() {
        Path projectDir = Paths.get(System.getProperty("user.dir"));
        List<Path> candidates = List.of(
                projectDir.resolve("build").resolve("patchright-driver"),
                projectDir.resolve("patchright-driver"),
                projectDir.getParent() == null ? projectDir
                        : projectDir.getParent().resolve("build").resolve("patchright-driver"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("package").resolve("cli.js"))) {
                return candidate.toAbsolutePath();
            }
        }
        return null;
    }

    /**
     * 从 PATH 里找 node 可执行文件。
     */
    private static String locateNodeExecutable() {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows");
        String exe = windows ? "node.exe" : "node";
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String entry : path.split(java.io.File.pathSeparator)) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                Path candidate = Paths.get(entry.trim()).resolve(exe);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().toString();
                }
            } catch (Exception ignore) {
                // PATH 里可能有非法路径，跳过
            }
        }
        return null;
    }
}
