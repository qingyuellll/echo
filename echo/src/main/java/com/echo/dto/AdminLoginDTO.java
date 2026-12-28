package com.echo.dto;

import lombok.Data;

/**
 * 管理员登录数据传输对象
 *
 * @author tulip
 */
@Data
public class AdminLoginDTO {
    private String phone;
    private String code;
    private String password;
    /** 图形验证码ID（GET /admin/captcha 返回） */
    private String captchaId;
    /** 图形验证码答案 */
    private String captcha;
}
