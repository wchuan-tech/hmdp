package com.xiangli.evaluation;

import java.util.List;

/** 评估异常：单条用例内的错误，由 runner 捕获并记录，不中断整批。 */
public class EvalException extends RuntimeException {
    public EvalException(String message) {
        super(message);
    }

    public EvalException(String message, Throwable cause) {
        super(message, cause);
    }
}
