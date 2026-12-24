package io.github.heartfire.policytong.policy.access;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 解析客户端来源 IP：
 * 直连时取连接来源地址；只有连接来源属于可信代理时，才采信 X-Forwarded-For / X-Real-IP，
 * 并从右往左跳过可信代理，避免客户端自行伪造请求头绕过限流。
 */
public final class ClientIpResolver {
    private static final Pattern IPV4 = Pattern.compile(
            "^(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9a-fA-F:.]+$");

    private final List<ProxyRule> trusted;

    public ClientIpResolver(String trustedProxies) {
        this.trusted = parseTrusted(trustedProxies);
    }

    public String resolve(HttpServletRequest request) {
        String remote = normalize(request.getRemoteAddr());
        if (remote == null) return "unknown";
        if (trusted.isEmpty() || !isTrusted(remote)) return remote;

        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String leftmost = null;
            String[] parts = forwarded.split(",");
            for (int i = parts.length - 1; i >= 0; i--) {
                String candidate = normalize(parts[i]);
                if (candidate == null) continue;
                if (leftmost == null) leftmost = candidate;
                if (!isTrusted(candidate)) return candidate;
            }
            if (leftmost != null) return leftmost;
        }
        String realIp = normalize(request.getHeader("X-Real-IP"));
        if (realIp != null) return realIp;
        return remote;
    }

    private boolean isTrusted(String ip) {
        InetAddress address = parseAddress(ip);
        if (address == null) return false;
        for (ProxyRule rule : trusted) {
            if (rule.matches(address)) return true;
        }
        return false;
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return parseAddress(trimmed) == null ? null : trimmed;
    }

    private static boolean isIpLiteral(String value) {
        if (value == null || value.isBlank()) return false;
        if (IPV4.matcher(value).matches()) return true;
        return value.indexOf(':') >= 0 && IPV6_CHARS.matcher(value).matches();
    }

    private static InetAddress parseAddress(String value) {
        if (!isIpLiteral(value)) return null;
        try {
            return InetAddress.getByName(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<ProxyRule> parseTrusted(String raw) {
        List<ProxyRule> rules = new ArrayList<>();
        if (raw == null || raw.isBlank()) return rules;
        for (String part : raw.split(",")) {
            String entry = part.trim();
            if (entry.isEmpty()) continue;
            String addressPart = entry;
            int prefix = -1;
            int slash = entry.indexOf('/');
            if (slash >= 0) {
                addressPart = entry.substring(0, slash).trim();
                try {
                    prefix = Integer.parseInt(entry.substring(slash + 1).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
            }
            InetAddress base = parseAddress(addressPart);
            if (base == null) continue;
            byte[] bytes = base.getAddress();
            int maxBits = bytes.length * 8;
            int bits = prefix < 0 ? maxBits : prefix;
            if (bits < 0 || bits > maxBits) continue;
            rules.add(new ProxyRule(bytes, bits));
        }
        return rules;
    }

    private record ProxyRule(byte[] network, int prefixBits) {
        boolean matches(InetAddress address) {
            byte[] candidate = address.getAddress();
            if (candidate.length != network.length) return false;
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != network[i]) return false;
            }
            int remainingBits = prefixBits % 8;
            if (remainingBits == 0) return true;
            int mask = 0xFF << (8 - remainingBits);
            return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
