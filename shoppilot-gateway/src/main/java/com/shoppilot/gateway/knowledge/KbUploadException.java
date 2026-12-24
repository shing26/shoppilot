package com.shoppilot.gateway.knowledge;

/**
 * AC-KB-1：上传解析与编排共用的显式失败。
 *
 * <p>{@code downstream=true} 只用于 biz-mock 的 404/409 业务拒绝，控制器保留其
 * {@code {"error":"..."}} 形状；其余错误一律经网关 {@code ApiErrorWriter} 输出统一信封。
 */
public class KbUploadException extends RuntimeException {

    private final int status;
    private final String code;
    private final boolean downstream;

    public KbUploadException(int status, String code, String message, boolean downstream) {
        super(message);
        this.status = status;
        this.code = code;
        this.downstream = downstream;
    }

    public KbUploadException(int status, String code, String message) {
        this(status, code, message, false);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public boolean downstream() {
        return downstream;
    }
}
