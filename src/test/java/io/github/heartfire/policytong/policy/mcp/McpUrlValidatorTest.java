package io.github.heartfire.policytong.policy.mcp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class McpUrlValidatorTest {
    @Test void rejectsNonHttpAndCredentialsAndPrivateAddresses() {
        var strict = new McpUrlValidator(false);
        assertThrows(IllegalArgumentException.class, () -> strict.validate("file:///etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("ftp://example.com/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("https://user:pass@example.com/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://127.0.0.1:8080/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://localhost:8080/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://10.1.2.3/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://192.168.1.10/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://169.254.169.254/latest/meta-data"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://[::1]:8080/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("http://[fc00::1]/mcp"));
        assertThrows(IllegalArgumentException.class, () -> strict.validate(""));
        assertThrows(IllegalArgumentException.class, () -> strict.validate("not a url"));
    }

    @Test void allowsPublicAddressAndLoopbackWhenConfigured() {
        var strict = new McpUrlValidator(false);
        assertEquals("https://93.184.216.34/mcp", strict.validate("https://93.184.216.34/mcp").toString());
        var local = new McpUrlValidator(true);
        assertEquals("http://127.0.0.1:8080/mcp", local.validate("http://127.0.0.1:8080/mcp").toString());
        // 回环放开也不应放行内网与链路本地
        assertThrows(IllegalArgumentException.class, () -> local.validate("http://192.168.1.10/mcp"));
        assertThrows(IllegalArgumentException.class, () -> local.validate("http://169.254.169.254/mcp"));
    }
}
