package com.xiangli.infrastructure.amap;

/**
 * 调用高德接口失败。
 * <p>
 * 带上高德的 {@code infocode}，便于排查 Key 无效、配额超限、请求过于频繁等问题。
 */
public class AmapApiException extends RuntimeException {

    private final String infocode;

    public AmapApiException(String message, String infocode) {
        super(message);
        this.infocode = infocode;
    }

    public AmapApiException(String message, String infocode, Throwable cause) {
        super(message, cause);
        this.infocode = infocode;
    }

    public String getInfocode() {
        return infocode;
    }
}
