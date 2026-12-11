package cn.net.pap.common.core.util;

import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * IP 地址工具类。
 * <p>
 * 提供两类能力：
 * </p>
 * <ul>
 *     <li><b>内网/保留地址判断与地址段匹配</b>：支持 IPv4 与 IPv6，基于 JDK 原生 API 和私有地址段规则，
 *     适用于服务端内网访问限制、日志分析筛选公网 IP、网络拓扑判断等场景；</li>
 *     <li><b>客户端真实 IP 解析</b>：按“先校验直连对端是否可信代理、再从右往左取第一个非代理地址”的规则，
 *     从 {@code X-Forwarded-For} 中还原真实客户端 IP。</li>
 * </ul>
 *
 * <p>内网判断规则包括：</p>
 * <ul>
 *     <li>环回地址（Loopback）：127.0.0.0/8, ::1</li>
 *     <li>链路本地地址（Link-Local）：169.254.0.0/16, fe80::/10</li>
 *     <li>站点本地地址（Site-Local）：10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7</li>
 *     <li>其他保留地址：组播地址、E类保留地址、文档测试地址等</li>
 * </ul>
 *
 * <p>客户端真实 IP 解析规则：</p>
 * <ul>
 *     <li>对端地址不在可信代理网段内时，转发头一律不采信，直接返回对端地址，避免客户端直连伪造；</li>
 *     <li>对端可信时，从 {@code X-Forwarded-For} 链最右侧向左扫描，跳过可信代理，
 *     返回第一个非代理地址，即“离调用方最近的、可被可信代理背书的客户端地址”；</li>
 *     <li>链中出现无法解析的值时立即回退为对端地址（fail-closed），避免畸形值把取值位置挤偏；</li>
 *     <li>只解析 {@code X-Forwarded-For}；RFC 7239 的 {@code Forwarded} 头未做解析，
 *     如需支持可由调用方提取 {@code for=} 参数值后传入；</li>
 *     <li>支持 {@code 1.2.3.4:5678}、{@code [2001:db8::1]:443}、{@code fe80::1%eth0}、
 *     {@code ::ffff:1.2.3.4} 等常见写法，返回值统一为不带端口与区域标识的地址；
 *     IPv6 采用 JDK {@link InetAddress#getHostAddress()} 的展开形式
 *     （如 {@code 2001:db8:0:0:0:0:0:1}），便于字符串判等与入库。</li>
 * </ul>
 * <p><b>注意</b>：真实 IP 解析只影响调用它的业务代码。若希望日志、安全框架、限流等既有依赖
 * 也拿到真实 IP，需要在请求入口统一改写 {@code getRemoteAddr()}，
 * 例如 Servlet 的 Filter + HttpServletRequestWrapper，或容器自带的 Valve
 * （Tomcat 的 RemoteIpValve）；两者不可叠加使用，否则可信代理校验会失去基准。</p>
 *
 * @author
 * @since 17
 */
public class IpUtil {

    /**
     * <p>日志记录器。</p>
     */
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(IpUtil.class);

    /**
     * 默认可信代理网段：回环、私网、链路本地（覆盖 IPv4 与 IPv6）。
     */
    public static final List<String> DEFAULT_TRUSTED_PROXIES = List.of(
            "127.0.0.0/8",
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16",
            "169.254.0.0/16",
            "::1/128",
            "fc00::/7",
            "fe80::/10");

    /**
     * 私有构造方法，防止实例化工具类。
     * <p>
     * 工具类中的所有方法均为静态方法，无需创建实例。
     * </p>
     */
    private IpUtil() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }

    /**
     * 判断给定的 IP 地址字符串是否为内网地址。
     *
     * @param ip IP 地址字符串，支持 IPv4 和 IPv6 格式
     * @return 如果是内网地址返回 {@code true}，否则返回 {@code false}；
     * 如果 IP 地址为 {@code null}、空白字符串或解析失败，返回 {@code false}
     */
    public static boolean isInternalIp(String ip) {
        if (ip == null || ip.isBlank() || !isIpLiteral(ip)) {
            return false;
        }
        try {
            InetAddress address = InetAddress.getByName(ip);
            return isInternalAddress(address);
        } catch (UnknownHostException e) {
            log.error("IP 解析失败, ip={}", ip, e);
            return false;
        }
    }

    /**
     * 判断给定的 {@link InetAddress} 对象是否为内网地址。
     *
     * @param address InetAddress 对象，不能为 {@code null}
     * @return 如果是内网地址返回 {@code true}，否则返回 {@code false}；
     * 如果 address 为 {@code null}，返回 {@code false}
     */
    public static boolean isInternalAddress(InetAddress address) {
        if (address == null) {
            return false;
        }
        // 环回地址
        if (address.isLoopbackAddress()) {
            return true;
        }
        // 链路本地地址
        if (address.isLinkLocalAddress()) {
            return true;
        }
        // 站点本地地址（注意：Java 的 isSiteLocalAddress 不支持 fc00::/7）
        if (address.isSiteLocalAddress()) {
            return true;
        }

        // 手动判断 IPv6 唯一本地地址 (ULA) fc00::/7
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            // fc00::/7 的第一个字节应该是 0xfc 或 0xfd
            if (bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC) {
                return true;
            }
        }

        // IPv4 额外保留地址段判断
        if (address instanceof Inet4Address) {
            return isInternalIPv4(address.getAddress());
        }
        return false;
    }

    /**
     * 判断 IPv4 地址是否为内网或保留地址。
     * <p>
     * 除了标准的私有地址段外，还包含了以下保留地址段：
     * <ul>
     *     <li>0.0.0.0/8 - 当前网络（通常视为内网）</li>
     *     <li>127.0.0.0/8 - 环回地址</li>
     *     <li>169.254.0.0/16 - 链路本地地址</li>
     *     <li>192.0.2.0/24 - 文档和示例地址（TEST-NET-1）</li>
     *     <li>198.18.0.0/15 - 网络基准测试地址</li>
     *     <li>203.0.113.0/24 - 文档和示例地址（TEST-NET-3）</li>
     *     <li>224.0.0.0/4 - 组播地址</li>
     *     <li>240.0.0.0/4 - 保留地址（E类地址）</li>
     * </ul>
     * </p>
     *
     * @param bytes IPv4 地址的字节数组，长度为 4，不能为 {@code null}
     * @return 如果是内网或保留地址返回 {@code true}，否则返回 {@code false}
     */
    private static boolean isInternalIPv4(byte[] bytes) {
        if (bytes == null || bytes.length != 4) {
            return false;
        }

        int first = bytes[0] & 0xFF;
        int second = bytes[1] & 0xFF;
        int third = bytes[2] & 0xFF;

        // 标准私有地址段 10.0.0.0/8
        if (first == 10) {
            return true;
        }
        // 172.16.0.0/12
        if (first == 172 && (second >= 16 && second <= 31)) {
            return true;
        }
        // 192.168.0.0/16
        if (first == 192 && second == 168) {
            return true;
        }

        // 环回地址// 127.0.0.0/8
        if (first == 127) {
            return true;
        }

        // 链路本地地址// 169.254.0.0/16
        if (first == 169 && second == 254) {
            return true;
        }

        // 当前网络（通常视为内网）// 0.0.0.0/8
        if (first == 0) {
            return true;
        }

        // 文档和测试地址// 192.0.2.0/24 (TEST-NET-1)
        if (first == 192 && second == 0 && third == 2) {
            return true;
        }
        // 198.18.0.0/15 (Benchmarking)
        if (first == 198 && (second == 18 || second == 19)) {
            return true;
        }
        // 203.0.113.0/24 (TEST-NET-3)
        if (first == 203 && second == 0 && third == 113) {
            return true;
        }

        // 组播地址// 224.0.0.0/4
        if (first >= 224 && first <= 239) {
            return true;
        }

        // 保留地址（E类地址）// 240.0.0.0/4
        if (first >= 240 && first <= 255) {
            return true;
        }

        return false;
    }

    /**
     * 判断给定的主机名是否为内网地址。
     * <p>
     * 该方法会解析主机名为 {@link InetAddress}，然后判断是否为内网地址。
     * </p>
     *
     * @param host 主机名或 IP 地址字符串，不能为 {@code null}
     * @return 如果是内网地址返回 {@code true}，否则返回 {@code false}
     * @throws UnknownHostException 如果无法解析主机名时抛出此异常
     */
    public static boolean isInternalHost(String host) throws UnknownHostException {
        if (host == null || host.isBlank()) {
            return false;
        }
        return isInternalAddress(InetAddress.getByName(host));
    }


    /**
     * 判断目标 IP 是否在配置的 IP 地址段列表中
     *
     * @param targetIp   目标 IP 地址（真实 IP）
     * @param ipPatterns IP 地址段配置列表，支持 CIDR、单个IP、范围等格式
     * @return 如果目标 IP 在任一配置段内返回 {@code true}，否则返回 {@code false}
     */
    public static boolean isIpInRanges(String targetIp, List<String> ipPatterns) {
        if (targetIp == null || targetIp.isBlank() || ipPatterns == null || ipPatterns.isEmpty()) {
            return false;
        }

        for (String pattern : ipPatterns) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            if (isIpInRange(targetIp, pattern.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断目标 IP 是否匹配单个 IP 地址段规则
     *
     * @param targetIp 目标 IP 地址
     * @param pattern  IP 地址段规则（CIDR、单个IP、范围、通配符）
     * @return 如果匹配则返回 {@code true}
     */
    private static boolean isIpInRange(String targetIp, String pattern) {
        try {
            // 1. CIDR 格式：192.168.1.0/24
            if (pattern.contains("/")) {
                return matchCidr(targetIp, pattern);
            }

            // 2. IP 范围格式：192.168.1.1-192.168.1.100
            if (pattern.contains("-")) {
                return matchRange(targetIp, pattern);
            }

            // 3. 通配符格式：192.168.1.*
            if (pattern.contains("*")) {
                return matchWildcard(targetIp, pattern);
            }

            // 4. 单个 IP 格式：192.168.1.1
            return matchSingle(targetIp, pattern);

        } catch (UnknownHostException e) {
            log.error("IP 地址段匹配解析失败, targetIp={}, pattern={}", targetIp, pattern, e);
            return false;
        }
    }

    /**
     * 单个 IP 匹配。
     * <p>
     * 双方均为 IP 字面量时按地址字节比较，避免 IPv6 缩写形式（{@code ::1}）与
     * 展开形式（{@code 0:0:0:0:0:0:0:1}）不相等的问题；任一方不是字面量时退化为字符串相等。
     * </p>
     *
     * @param targetIp 目标 IP
     * @param pattern  单个 IP 规则
     * @return 是否匹配
     * @throws UnknownHostException IP 解析异常
     */
    private static boolean matchSingle(String targetIp, String pattern) throws UnknownHostException {
        if (!isIpLiteral(targetIp) || !isIpLiteral(pattern)) {
            return targetIp.equals(pattern);
        }
        byte[] targetBytes = InetAddress.getByName(targetIp).getAddress();
        byte[] patternBytes = InetAddress.getByName(pattern).getAddress();
        return Arrays.equals(targetBytes, patternBytes);
    }

    /**
     * CIDR 格式匹配
     * <p>
     * 示例：192.168.1.0/24 匹配 192.168.1.1 ~ 192.168.1.254
     * </p>
     *
     * @param targetIp 目标 IP
     * @param cidr     CIDR 格式字符串
     * @return 是否匹配
     * @throws UnknownHostException IP 解析异常
     */
    private static boolean matchCidr(String targetIp, String cidr) throws UnknownHostException {
        String[] parts = cidr.split("/");
        if (parts.length != 2) {
            return false;
        }

        String networkIp = parts[0];
        int prefixLength;
        try {
            prefixLength = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            log.error("CIDR 前缀长度解析失败, cidr={}", cidr, e);
            return false;
        }

        // 获取 IP 地址的字节数组
        byte[] targetBytes = InetAddress.getByName(targetIp).getAddress();
        byte[] networkBytes = InetAddress.getByName(networkIp).getAddress();

        // 检查 IP 版本是否一致
        if (targetBytes.length != networkBytes.length) {
            return false;
        }

        // 计算掩码并比较
        int maxPrefixLength = targetBytes.length * 8;
        if (prefixLength < 0 || prefixLength > maxPrefixLength) {
            return false;
        }

        int fullBytes = prefixLength / 8;
        int remainingBits = prefixLength % 8;

        // 比较完整字节
        for (int i = 0; i < fullBytes; i++) {
            if (targetBytes[i] != networkBytes[i]) {
                return false;
            }
        }

        // 比较剩余位
        if (remainingBits > 0) {
            int mask = 0xFF << (8 - remainingBits);
            int targetLastByte = targetBytes[fullBytes] & 0xFF;
            int networkLastByte = networkBytes[fullBytes] & 0xFF;
            if ((targetLastByte & mask) != (networkLastByte & mask)) {
                return false;
            }
        }

        return true;
    }

    /**
     * IP 范围格式匹配
     * <p>
     * 示例：192.168.1.1-192.168.1.100
     * </p>
     *
     * @param targetIp 目标 IP
     * @param range    IP 范围字符串
     * @return 是否在范围内
     * @throws UnknownHostException IP 解析异常
     */
    private static boolean matchRange(String targetIp, String range) throws UnknownHostException {
        String[] parts = range.split("-");
        if (parts.length != 2) {
            return false;
        }

        String startIp = parts[0].trim();
        String endIp = parts[1].trim();

        // 增加空字符串验证
        if (startIp.isEmpty() || endIp.isEmpty()) {
            return false;
        }

        InetAddress targetAddr = InetAddress.getByName(targetIp);
        InetAddress startAddr = InetAddress.getByName(parts[0].trim());
        InetAddress endAddr = InetAddress.getByName(parts[1].trim());

        // 检查 IP 版本一致
        if (targetAddr.getAddress().length != startAddr.getAddress().length) {
            return false;
        }

        BigInteger target = new BigInteger(1, targetAddr.getAddress());
        BigInteger start = new BigInteger(1, startAddr.getAddress());
        BigInteger end = new BigInteger(1, endAddr.getAddress());

        return target.compareTo(start) >= 0 && target.compareTo(end) <= 0;
    }

    /**
     * 通配符格式匹配
     * <p>
     * 示例：192.168.1.* 匹配 192.168.1.0 ~ 192.168.1.255
     * </p>
     *
     * @param targetIp 目标 IP
     * @param wildcard 通配符格式字符串
     * @return 是否匹配
     */
    private static boolean matchWildcard(String targetIp, String wildcard) {
        // 将通配符转换为正则表达式
        String regex = wildcard.replace(".", "\\.").replace("*", "\\d{1,3}").replace("?", "\\d{1,3}");

        // 对于 IPv4 地址，确保每个段都是 0-255 的数字
        regex = regex.replace("\\d{1,3}", "(?:25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)");

        return targetIp.matches(regex);
    }

    /**
     * <p>按默认可信代理网段解析客户端真实 IP。</p>
     *
     * @param peer         直连对端地址，一般取自 {@code request.getRemoteAddr()}
     * @param forwardedFor {@code X-Forwarded-For} 头的原始值，可为 {@code null}
     * @return 真实客户端 IP；对端不可信或无法判定时返回对端地址
     */
    public static String resolveClientIp(String peer, String forwardedFor) {
        return resolveClientIp(peer, forwardedFor == null ? List.of() : List.of(forwardedFor),
                DEFAULT_TRUSTED_PROXIES);
    }

    /**
     * <p>按默认可信代理网段解析客户端真实 IP，支持同名头出现多次的多值场景。</p>
     *
     * @param peer               直连对端地址
     * @param forwardedForValues {@code X-Forwarded-For} 头的所有原始值，可为 {@code null}
     * @return 真实客户端 IP；对端不可信或无法判定时返回对端地址
     */
    public static String resolveClientIp(String peer, List<String> forwardedForValues) {
        return resolveClientIp(peer, forwardedForValues, DEFAULT_TRUSTED_PROXIES);
    }

    /**
     * <p>按指定的可信代理网段解析客户端真实 IP。</p>
     * <p>该重载对 {@code trustedProxies} 按字面值处理：为空表示“前面没有可信代理”，
     * 此时所有转发头一律忽略，返回值恒等于对端地址（最安全的默认值）。
     * 如果需要通用的私网假设，请显式传入 {@link #DEFAULT_TRUSTED_PROXIES} 或使用两参数重载。</p>
     * <p>可信代理网段支持 CIDR、单个 IP，复用 {@link #isIpInRanges(String, List)} 的匹配规则。</p>
     *
     * @param peer               直连对端地址
     * @param forwardedForValues {@code X-Forwarded-For} 头的所有原始值，可为 {@code null}
     * @param trustedProxies     可信代理网段列表，为空表示不信任任何转发头
     * @return 真实客户端 IP；对端不可信或无法判定时返回对端地址
     */
    public static String resolveClientIp(String peer, List<String> forwardedForValues, List<String> trustedProxies) {
        String peerIp = normalizeAddress(peer);
        if (peerIp == null) {
            return peer == null ? "" : peer.trim();
        }
        if (!isTrustedProxy(peerIp, trustedProxies)) {
            // 对端不是可信代理：转发头全部视为客户端伪造
            return peerIp;
        }
        List<String> chain = splitForwardedFor(forwardedForValues);
        for (int i = chain.size() - 1; i >= 0; i--) {
            String ip = normalizeAddress(chain.get(i));
            if (ip == null) {
                // 右侧出现无法解析的值：放弃解析，回退为对端地址（fail-closed）
                return peerIp;
            }
            if (!isTrustedProxy(ip, trustedProxies)) {
                return ip;
            }
        }
        return peerIp;
    }

    /**
     * <p>判断给定地址是否命中可信代理网段。</p>
     *
     * @param ip             待判断的地址
     * @param trustedProxies 可信代理网段列表（CIDR、单个 IP、范围、通配符均可）；为空表示不信任任何地址
     * @return 命中返回 {@code true}；地址非法或不命中返回 {@code false}
     */
    public static boolean isTrustedProxy(String ip, List<String> trustedProxies) {
        String normalized = normalizeAddress(ip);
        if (normalized == null) {
            return false;
        }
        return isIpInRanges(normalized, trustedProxies);
    }

    /**
     * 展开 {@code X-Forwarded-For} 的所有头值为单条链，保持原有顺序。
     *
     * @param forwardedForValues 头的原始值列表
     * @return 按出现顺序拆分的地址链，不含空白项
     */
    private static List<String> splitForwardedFor(List<String> forwardedForValues) {
        if (forwardedForValues == null || forwardedForValues.isEmpty()) {
            return List.of();
        }
        List<String> chain = new ArrayList<>(forwardedForValues.size());
        for (String value : forwardedForValues) {
            if (value == null) {
                continue;
            }
            for (String token : value.split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    chain.add(trimmed);
                }
            }
        }
        return chain;
    }

    /**
     * 归一化地址：去掉引号、端口、方括号与 IPv6 区域标识，并校验为 IP 字面量。
     *
     * @param raw 原始地址
     * @return 归一化后的地址，无法识别时返回 {@code null}
     */
    private static String normalizeAddress(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        while (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1).trim();
        }
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            if (end < 0) {
                return null;
            }
            value = value.substring(1, end);
        } else if (isIpv4WithPort(value)) {
            value = value.substring(0, value.indexOf(':'));
        }
        int zone = value.indexOf('%');
        if (zone >= 0) {
            value = value.substring(0, zone);
        }
        if (!isIpLiteral(value)) {
            return null;
        }
        try {
            return InetAddress.getByName(value).getHostAddress();
        } catch (UnknownHostException e) {
            log.error("IP 解析失败, ip={}", value, e);
            return null;
        }
    }

    /**
     * 判断是否为 {@code 1.2.3.4:5678} 形式的 IPv4+端口。
     *
     * @param value 原始地址
     * @return 匹配返回 {@code true}
     */
    private static boolean isIpv4WithPort(String value) {
        int colon = value.indexOf(':');
        if (colon <= 0 || colon != value.lastIndexOf(':')) {
            return false;
        }
        String host = value.substring(0, colon);
        String port = value.substring(colon + 1);
        if (port.isEmpty() || !isIPv4Literal(host)) {
            return false;
        }
        for (int i = 0; i < port.length(); i++) {
            if (!Character.isDigit(port.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * IPv4 地址转换为 long 类型（用于范围比较） 支持 IPv6
     *
     * @param ip IPv4 地址字符串
     * @return long 类型的 IP 值
     * @throws UnknownHostException IP 解析异常
     */
    private static BigInteger ipToLong(String ip) throws UnknownHostException {
        InetAddress address = InetAddress.getByName(ip);
        byte[] bytes = address.getAddress();
        return new BigInteger(1, bytes);
    }

    /**
     * 判断字符串是否为合法的 IP（IPv4 或 IPv6）字面量格式。
     * <p>
     * 本方法仅做字面量格式检查，不触发任何 DNS 解析，用于防止非法 IP 字符串触发外部域名解析。
     * </p>
     *
     * @param ip 待校验的 IP 字符串
     * @return 如果是合法的 IPv4 或 IPv6 格式返回 {@code true}，否则返回 {@code false}
     */
    public static boolean isIpLiteral(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        return isIPv4Literal(ip) || isIPv6Literal(ip);
    }

    /**
     * 判断字符串是否为合法的 IPv4 点分十进制字面量格式。
     *
     * @param ip 待校验字符串
     * @return 如果是合法的 IPv4 地址返回 {@code true}
     */
    private static boolean isIPv4Literal(String ip) {
        int dotCount = 0;
        int len = ip.length();
        if (len < 7 || len > 15) {
            return false;
        }
        int current = 0;
        int digits = 0;
        for (int i = 0; i < len; i++) {
            char c = ip.charAt(i);
            if (c == '.') {
                if (digits == 0 || current > 255) {
                    return false;
                }
                if (digits > 1 && ip.charAt(i - digits) == '0') {
                    return false;
                }
                dotCount++;
                current = 0;
                digits = 0;
            } else if (c >= '0' && c <= '9') {
                current = current * 10 + (c - '0');
                digits++;
                if (digits > 3) {
                    return false;
                }
            } else {
                return false;
            }
        }
        if (dotCount != 3 || digits == 0 || current > 255) {
            return false;
        }
        if (digits > 1 && ip.charAt(len - digits) == '0') {
            return false;
        }
        return true;
    }

    /**
     * 判断字符串是否为合法的 IPv6 字面量格式。
     *
     * @param ip 待校验字符串
     * @return 如果是合法的 IPv6 地址返回 {@code true}
     */
    private static boolean isIPv6Literal(String ip) {
        if (ip == null || ip.isEmpty()) {
            return false;
        }
        String str = ip;
        if (str.startsWith("[") && str.endsWith("]")) {
            str = str.substring(1, str.length() - 1);
        }
        int scopeIdx = str.indexOf('%');
        if (scopeIdx != -1) {
            str = str.substring(0, scopeIdx);
        }
        if ("::".equals(str)) {
            return true;
        }
        if (!str.contains(":")) {
            return false;
        }
        int doubleColonIdx = str.indexOf("::");
        if (doubleColonIdx != -1 && str.indexOf("::", doubleColonIdx + 2) != -1) {
            return false;
        }
        if (str.startsWith(":") && !str.startsWith("::")) {
            return false;
        }
        if (str.endsWith(":") && !str.endsWith("::")) {
            return false;
        }

        String[] parts = str.split(":", -1);
        if (doubleColonIdx == -1) {
            if (parts.length != 8) {
                return false;
            }
        } else {
            if (parts.length > 9) {
                return false;
            }
        }

        int emptyParts = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                emptyParts++;
                if (emptyParts > 2) {
                    return false;
                }
                continue;
            }
            if (part.length() > 4) {
                if (i == parts.length - 1 && isIPv4Literal(part)) {
                    continue;
                }
                return false;
            }
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                boolean isHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                if (!isHex) {
                    return false;
                }
            }
        }
        return true;
    }

}
