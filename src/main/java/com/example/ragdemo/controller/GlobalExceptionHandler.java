package com.example.ragdemo.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.example.ragdemo.common.RequestContext;
import com.example.ragdemo.common.Result;

import lombok.extern.slf4j.Slf4j;

/**
 * 全局异常响应（P1-B / R-C5）。
 *
 * <p>合同：
 * <ul>
 *   <li>参数类错误 → 400，返回可理解的业务信息（仍做敏感片段脱敏）；</li>
 *   <li>状态/未知异常 → 500，**只返回通用文案**，不返回异常 message/堆栈/SQL/路径；</li>
 *   <li>所有错误都带 {@code requestId}（来自 MDC，由 {@code RequestIdFilter} 注入）；</li>
 *   <li>服务端记录完整堆栈（含 requestId），不因日志失败影响响应。</li>
 * </ul>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final String GENERIC_MESSAGE = "服务内部错误，请联系维护者并提供 requestId";

    @ExceptionHandler({MethodArgumentNotValidException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleValidation(Exception e) {
        log.warn("请求参数不合法: requestId={}, type={}", requestId(), e.getClass().getSimpleName());
        return Result.fail(400, "请求参数不合法");
    }

    /** 未知路径/静态资源缺失必须保持 404（否则会被兜底成 500）。 */
    @ExceptionHandler({org.springframework.web.servlet.resource.NoResourceFoundException.class,
            org.springframework.web.servlet.NoHandlerFoundException.class})
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Result<?> handleNotFound(Exception e) {
        return Result.fail(404, "资源不存在");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleBadRequest(IllegalArgumentException e) {
        String message = sanitize(e.getMessage());
        log.warn("业务参数错误: requestId={}, message={}", requestId(), message);
        return Result.fail(400, message);
    }

    /** 状态机/配置类异常属于服务端问题：返回通用文案，避免泄露内部状态。 */
    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Result<?> handleIllegalState(IllegalStateException e) {
        log.error("服务状态异常: requestId={}, type={}", requestId(), e.getClass().getSimpleName(), e);
        return Result.fail(500, GENERIC_MESSAGE);
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Result<?> handleInternalError(Exception e) {
        // 只记录类型与堆栈（堆栈可能包含内部路径，仅落服务端日志，不返回客户端）
        log.error("未处理异常: requestId={}, type={}", requestId(), e.getClass().getSimpleName(), e);
        return Result.fail(500, GENERIC_MESSAGE);
    }

    private String requestId() {
        String id = RequestContext.currentRequestId();
        return id == null ? "-" : id;
    }

    /** 脱敏：连接串、API key 形态、password 赋值等不得出现在 400 文案里。 */
    static String sanitize(String message) {
        if (message == null || message.isBlank()) {
            return "请求参数不合法";
        }
        String cleaned = message
                .replaceAll("(?i)jdbc:[^\\s,;]+", "jdbc:***")
                .replaceAll("(?i)sk-[A-Za-z0-9_-]+", "sk-***")
                .replaceAll("(?i)(password|passwd|secret|token|api-key)\\s*[=:]\\s*\\S+", "$1=***");
        return cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
    }
}