package com.echo.dto;

import com.echo.constants.AuthMessages;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

import javax.validation.constraints.Pattern;

@Data
public class LoginFormDTO {
    @Pattern(regexp = "^1[3-9]\\d{9}$", message = AuthMessages.PHONE_FORMAT_INVALID)
    private String phone;

    private String code;

    /** 登录仅限制上限：老账号可能仍是 6 位等弱密码，允许正常密码登录；新密码统一要求 8 位以上 */
    @Length(max = 128, message = AuthMessages.PASSWORD_MAX_LENGTH)
    private String password;
}
