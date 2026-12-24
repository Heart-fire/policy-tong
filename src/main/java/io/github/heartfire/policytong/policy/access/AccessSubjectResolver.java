package io.github.heartfire.policytong.policy.access;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import jakarta.servlet.http.HttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 将请求解析为限流主体标识：登录用户优先按用户 ID，未登录时按可信来源 IP 哈希。 */
public final class AccessSubjectResolver {
    private final ClientIpResolver clientIpResolver;

    public AccessSubjectResolver(ClientIpResolver clientIpResolver) {
        this.clientIpResolver = clientIpResolver;
    }

    public String resolve(UUID userId, HttpServletRequest request) {
        if (userId != null) return "user:" + userId;
        String ip = clientIpResolver.resolve(request);
        String digest = CorpusFiles.hash(ip.getBytes(StandardCharsets.UTF_8));
        return "guest:" + digest.substring(0, 16);
    }
}
