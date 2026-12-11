package cn.net.pap.example.admin.controller;

import cn.net.pap.common.core.util.IpUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@Tag(name = "域名接口", description = "获取请求的服务器域名")
public class DomainController {

    private static final Logger log = LoggerFactory.getLogger(DomainController.class);

    /**
     * <p>可信代理网段：本服务前面所有代理的地址/网段，逗号分隔。
     * 对应 yml 配置 {@code pap4j.web.client-ip.trusted-proxies}。</p>
     * <p>只有直连对端（{@code request.getRemoteAddr()}）命中这些网段时，才会采信
     * {@code X-Forwarded-For}，并从右往左取第一个非代理地址；否则一律返回直连对端地址。</p>
     * <ul>
     *     <li><b>留空</b>：不信任任何转发头，{@code clientIp} 恒等于 {@code remoteAddr}。
     *     最安全，但部署在代理后面时会取到代理的 IP；</li>
     *     <li><b>单层代理</b>：{@code "10.0.0.0/24"}；<b>多级代理</b>（如云 SLB + 自有代理）：
     *     {@code "10.0.0.0/24,100.64.0.0/10"}。链路上每个代理都要写，漏一个就会取到中间代理的 IP；</li>
     *     <li><b>填的是“代理的地址”，不是客户端网段</b>。不要把客户端可能来自的网段写进来，
     *     否则位于该网段的客户端可以直接伪造 IP；</li>
     *     <li><b>必须是逗号分隔的单行字符串</b>。写成 YAML 数组时 {@code @Value} 读不到
     *     （属性会展开成 {@code trusted-proxies[0]}），会静默退化成空列表。</li>
     * </ul>
     * <p>启动时会由 {@link #logTrustedProxies()} 打印实际生效的值，上线后核对一眼即可。</p>
     */
    @Value("${pap4j.web.client-ip.trusted-proxies:}")
    private List<String> trustedProxies;

    /**
     * 启动时打印生效的可信代理网段，便于上线后一眼核对配置是否生效。
     */
    @PostConstruct
    void logTrustedProxies() {
        if (trustedProxies.isEmpty()) {
            log.warn("[ClientIp] pap4j.web.client-ip.trusted-proxies 为空：不信任任何转发头，clientIp 恒等于 TCP 对端地址");
        } else {
            log.info("[ClientIp] pap4j.web.client-ip.trusted-proxies = {}：只有来自这些地址的 X-Forwarded-For 才会被采信", trustedProxies);
        }
    }

    @Operation(summary = "获取当前域名", description = "拦截所有匹配的请求路径并返回当前请求所使用的服务器主机域名。")
    @GetMapping(value = "*", produces="application/json;charset=UTF-8")
    public String index(HttpServletRequest request) {
        return request.getServerName().toString();
    }

    /**
     * <p>获取客户端真实 IP（示例）。</p>
     * <p>取值交给 {@link IpUtil#resolveClientIp(String, List, List)}：
     * 只有直连对端（{@code remoteAddr}）命中可信代理网段时才采信 {@code X-Forwarded-For}，
     * 并且从右往左取第一个非代理地址，因此客户端伪造的左值不生效。</p>
     *
     * @param request 当前请求
     * @return 真实客户端 IP 与容器视角的对端地址
     */
    @Operation(summary = "获取客户端真实IP",
            description = "按可信代理网段解析 X-Forwarded-For，返回真实客户端 IP 与容器视角的对端地址。")
    @GetMapping(value = "/client-ip", produces = "application/json;charset=UTF-8")
    public Map<String, Object> clientIp(HttpServletRequest request) {
        Map<String, Object> info = new LinkedHashMap<>(2);
        info.put("clientIp", IpUtil.resolveClientIp(
                request.getRemoteAddr(),
                Collections.list(request.getHeaders("X-Forwarded-For")),
                trustedProxies));
        info.put("remoteAddr", request.getRemoteAddr());
        return info;
    }

}
