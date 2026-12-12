package com.xiangli.modules.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 登录请求体。
 * <p>
 * 支持两种方式：手机号 + 验证码，或手机号 + 密码。
 * 这里只校验手机号格式，验证码/密码的具体校验在 Service 里做（要区分场景）。
 */
@Data
public class LoginFormDTO {

    @NotBlank(message = "手机号不能为空")
    @Pattern(regexp = "^1[3-9]\\d{9}$", message = "手机号格式错误")
    private String phone;

    private String code;

    private String password;
}
