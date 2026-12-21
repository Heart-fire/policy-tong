package io.github.heartfire.policytong.policy.kb;

/** 知识库业务异常，携带 HTTP 状态码与稳定错误码，Web 层只做映射。 */
public final class KbException extends RuntimeException {
    private final int status;
    private final String code;

    public KbException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }

    public String code() { return code; }

    public static KbException badRequest(String code, String message) { return new KbException(400, code, message); }

    public static KbException unauthorized(String message) { return new KbException(401, "LOGIN_REQUIRED", message); }

    public static KbException forbidden(String message) { return new KbException(403, "KB_FORBIDDEN", message); }

    public static KbException notFound(String message) { return new KbException(404, "KB_NOT_FOUND", message); }

    public static KbException conflict(String code, String message) { return new KbException(409, code, message); }
}
