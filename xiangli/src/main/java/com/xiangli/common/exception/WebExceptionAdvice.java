package com.xiangli.common.exception;

import com.xiangli.common.result.Result;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.stream.Collectors;

/**
 * 全局异常处理。
 * <p>
 * 上传过大和依赖不可用分别返回 413、503。业务校验错误保持 200，前端约定是
 * 「看 body 里的 success 字段」，直接返回 4xx 会让前端解析不到错误信息。
 * <p>
 * 参数校验失败属于「客户端传错」，用 warn 记录且不打印堆栈；
 * 其余运行时异常才用 error 记录完整堆栈。
 *
 * @author WChuan
 */
@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

    /**
     * @Valid 校验请求体失败（最常用）：取第一条错误信息返回。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result handleMethodArgumentNotValid(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .filter(m -> m != null && !m.isBlank())
                .findFirst()
                .orElse("参数校验失败");
        log.warn("参数校验失败: {}", msg);
        return Result.fail(msg);
    }

    /**
     * 表单绑定失败（非 JSON 请求体，例如 x-www-form-urlencoded）。
     */
    @ExceptionHandler(BindException.class)
    public Result handleBindException(BindException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .filter(m -> m != null && !m.isBlank())
                .findFirst()
                .orElse("参数校验失败");
        log.warn("参数绑定失败: {}", msg);
        return Result.fail(msg);
    }

    /**
     * 方法参数上的约束（@PathVariable / @RequestParam 配合 @Validated 使用）。
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result handleConstraintViolation(ConstraintViolationException e) {
        String msg = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining("；"));
        log.warn("参数约束不满足: {}", msg);
        return Result.fail(msg.isBlank() ? "参数校验失败" : msg);
    }

    /**
     * 请求体不是合法 JSON，或字段类型对不上（例如把 "abc" 传给 Long）。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result handleNotReadable(HttpMessageNotReadableException e) {
        log.warn("请求体解析失败: {}", e.getMessage());
        return Result.fail("请求体格式错误");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public Result uploadTooLarge() {
        return Result.fail("图片或请求体过大");
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class, CannotCreateTransactionException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Result dependencyUnavailable() {
        return Result.fail("数据服务暂时不可用，请稍后重试");
    }

    @ExceptionHandler(RuntimeException.class)
    public Result handleRuntimeException(RuntimeException e) {
        log.error(e.toString(), e);
        return Result.fail("服务器异常");
    }
}
