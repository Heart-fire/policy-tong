package io.github.heartfire.policytong.policy.access;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** AI 入口的访问策略：公网模式下启用按用户/游客 IP 的请求频率限制。 */
@Data
@ConfigurationProperties(prefix = "policy.access")
public class AiAccessProperties {
    /** internal：内网部署，不做个人频率限制；public：启用公网限流。 */
    private String mode = "internal";
    private int userPerMinute = 30;
    private int guestPerMinute = 10;
    private int windowSeconds = 60;
    /** 可信代理地址，逗号分隔，支持单个 IP 与 CIDR；为空时忽略转发请求头。 */
    private String trustedProxies = "";

    public boolean publicMode() {
        return "public".equalsIgnoreCase(mode == null ? "" : mode.trim());
    }
}
