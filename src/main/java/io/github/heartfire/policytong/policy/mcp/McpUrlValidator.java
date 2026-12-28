package io.github.heartfire.policytong.policy.mcp;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * 外部 MCP 服务 URL 校验：只允许 http/https，屏蔽回环、内网、链路本地（含云元数据 169.254.169.254）等地址。
 * 出站客户端同时关闭重定向，避免通过 302 绕过校验；DNS 重绑定残余风险由部署网络策略兜底。
 */
public final class McpUrlValidator {
    private final boolean allowLoopback;

    public McpUrlValidator(boolean allowLoopback) {
        this.allowLoopback = allowLoopback;
    }

    public URI validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) throw new IllegalArgumentException("服务 URL 不能为空");
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("服务 URL 格式不合法");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("服务 URL 只支持 http/https");
        }
        if (uri.getUserInfo() != null) throw new IllegalArgumentException("服务 URL 不允许包含用户信息");
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("服务 URL 缺少主机名");
        if (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535)) {
            throw new IllegalArgumentException("服务 URL 端口不合法");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("无法解析服务 URL 的主机名：" + host);
        }
        for (InetAddress address : addresses) {
            if (isBlocked(address)) {
                throw new IllegalArgumentException("服务 URL 指向受限地址：" + address.getHostAddress());
            }
        }
        return uri;
    }

    private boolean isBlocked(InetAddress address) {
        if (address.isLoopbackAddress()) return !allowLoopback;
        if (address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) return true;
        byte[] bytes = address.getAddress();
        if (bytes.length == 16) {
            int first = bytes[0] & 0xff;
            // IPv6 唯一本地地址 fc00::/7
            if ((first & 0xfe) == 0xfc) return true;
            // IPv4 映射地址 ::ffff:a.b.c.d
            boolean mapped = true;
            for (int i = 0; i < 10; i++) if (bytes[i] != 0) { mapped = false; break; }
            if (mapped && (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) {
                byte[] ipv4 = {bytes[12], bytes[13], bytes[14], bytes[15]};
                try {
                    return isBlocked(InetAddress.getByAddress(ipv4));
                } catch (UnknownHostException ignored) {
                    return true;
                }
            }
        }
        return false;
    }
}
