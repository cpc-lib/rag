package com.rag.api.common;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.Set;

/**
 * 出站 URL 安全校验（SSRF 防护），供 rag-api 与 rag-worker 共享。
 *
 * <p>策略：
 * <ul>
 *   <li>仅允许 http / https 协议；</li>
 *   <li>解析全部 DNS 记录（getAllByName），fail-closed（DNS 解析失败一律拒绝）；</li>
 *   <li>拦截回环、链路本地（含云元数据 169.254.0.0/16）、私网（RFC1918）、
 *       CGNAT（100.64.0.0/10）、IPv6 ULA（fc00::/7）、多播与未指定地址；</li>
 *   <li>拦截常见内部中间件端口；可选放行本地推理端口（Ollama 11434）。</li>
 * </ul>
 */
public final class OutboundUrlValidator {

    /** 本地推理白名单端口（Ollama）。 */
    public static final int LOCAL_INFERENCE_PORT = 11434;

    /** 平台内部中间件端口，禁止非平台管理员作为模型或图片下载地址。 */
    private static final Set<Integer> INTERNAL_PORTS = Set.of(
            3306, 6379, 9000, 9001, 9200, 19530, 2379, 2380, 5672, 15672, 8080);

    private OutboundUrlValidator() {
    }

    /**
     * 校验模型 Base URL：允许空值（走平台默认）；非空时拦截私网与中间件端口，
     * 仅在 allowLocalOllama=true 时放行本机/私网的 11434 端口。
     */
    public static void validateModelBaseUrl(String baseUrl, boolean allowLocalOllama) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return;
        }
        URI uri = parseHttpUri(baseUrl, "模型 Base URL");
        String host = uri.getHost();
        int port = resolvePort(uri);

        if (isPrivateOrUnresolvableHost(host)) {
            if (allowLocalOllama && port == LOCAL_INFERENCE_PORT && isResolvable(host)) {
                return;
            }
            throw new IllegalArgumentException(
                    "模型 Base URL 不允许指向本机/内网或无法解析的地址（本地推理请使用 11434 端口的 Ollama，其他内网模型请联系平台管理员）");
        }
        if (INTERNAL_PORTS.contains(port)) {
            throw new IllegalArgumentException("模型 Base URL 端口 " + port + " 为平台内部服务端口，禁止使用");
        }
    }

    /**
     * 校验公网下载 URL（如文生图上游返回的图片地址）：严格禁止任何内网、回环、元数据、不可解析主机与内部端口。
     */
    public static void validatePublicUrl(String url, String label) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException(label + " 不能为空");
        }
        URI uri = parseHttpUri(url, label);
        String host = uri.getHost();
        int port = resolvePort(uri);

        if (isPrivateOrUnresolvableHost(host)) {
            throw new IllegalArgumentException(label + " 不允许指向本机、内网或无法解析的地址");
        }
        if (INTERNAL_PORTS.contains(port)) {
            throw new IllegalArgumentException(label + " 端口 " + port + " 不允许访问");
        }
    }

    private static URI parseHttpUri(String raw, String label) {
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException(label + " 格式不合法");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException(label + " 只支持 http/https");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException(label + " 缺少主机名");
        }
        return uri;
    }

    private static int resolvePort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static boolean isResolvable(String host) {
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            return all != null && all.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断主机是否为本机/私网/保留地址，或 DNS 解析失败（fail-closed）。
     */
    static boolean isPrivateOrUnresolvableHost(String host) {
        String lower = host.toLowerCase();
        if ("localhost".equals(lower) || lower.endsWith(".localhost")) {
            return true;
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) {
                return true;
            }
            for (InetAddress addr : addrs) {
                if (isPrivateOrReservedAddress(addr)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            // fail-closed：无法解析的域名拒绝放行，防止绕过与 DNS 探测
            return true;
        }
    }

    /** 判断单个 IP 是否属于私网/回环/链路本地/CGNAT/ULA/多播等保留地址。 */
    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        if (addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isAnyLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (addr instanceof Inet4Address && bytes.length == 4) {
            return isReservedIpv4(bytes);
        }
        if (addr instanceof Inet6Address && bytes.length == 16) {
            // IPv6 ULA: fc00::/7
            int first = bytes[0] & 0xFF;
            if ((first & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4-mapped IPv6: ::ffff:a.b.c.d
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                byte[] v4 = new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
                return isReservedIpv4(v4);
            }
        }
        return false;
    }

    private static boolean isReservedIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        // 0.0.0.0/8 (本网络)
        if (b0 == 0) {
            return true;
        }
        // 10.0.0.0/8
        if (b0 == 10) {
            return true;
        }
        // 100.64.0.0/10 (CGNAT，阿里云/AWS 等云内网常用)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 127.0.0.0/8
        if (b0 == 127) {
            return true;
        }
        // 169.254.0.0/16 (链路本地 / 云元数据)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12
        if (b0 == 172 && (b1 & 0xF0) == 16) {
            return true;
        }
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 240.0.0.0/4 保留地址
        return b0 >= 240;
    }
}
