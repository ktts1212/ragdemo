package com.example.ragdemo.common;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 统一响应体。P1-B：错误响应可携带 {@code requestId} 便于与服务器日志关联；
 * 成功响应保持原结构（NON_NULL 不输出空字段，兼容旧客户端）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Result<T> {
    private int code;
    private String message;
    private T data;
    private String requestId;

    public Result(int code, String message, T data) {
        this(code, message, data, null);
    }

    public static <T> Result<T> success(T data) {
        return new Result<>(200, "success", data);
    }

    public static <T> Result<T> success() {
        return new Result<>(200, "success", null);
    }

    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null, RequestContext.currentRequestId());
    }

    public static <T> Result<T> fail(String message) {
        return fail(500, message);
    }
}