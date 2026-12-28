package com.echo.component.admin;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.echo.component.AuthComponent;
import com.echo.constants.AppMessages;
import com.echo.dto.*;
import com.echo.entity.Admin;
import com.echo.enums.AdminRoleLevel;
import com.echo.enums.AdminStatus;
import com.echo.mapper.AdminMapper;
import com.echo.utils.CsrfTokenUtil;
import com.echo.utils.PasswordEncoder;
import com.echo.utils.RedisConstants;
import com.echo.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.echo.utils.RedisConstants.*;

/**
 * 管理端认证协作者：验证码下发、图形验证码、登录、登出、改密与超级管理员初始化。
 * <p>
 * 从 AdminServiceImpl 拆出，管理端服务只保留入口鉴权与业务编排。
 *
 * @author echo
 */
@Slf4j
@Component
public class AdminAuthService {

    @Resource
    private AdminMapper adminMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private AuthComponent authComponent;

    @Resource
    private CsrfTokenUtil csrfTokenUtil;

    @Resource
    private DefaultRedisScript<Long> atomicCounterScript;

    /** 验证码重发最小间隔（秒）：距上次下发不足该值时拒绝重发 */
    private static final long CODE_RESEND_INTERVAL_SECONDS = 60L;

    private boolean isSuperAdmin() {
        AdminDTO admin = UserHolder.getAdmin();
        if (admin == null || admin.getRoleLevel() == null) {
            return false;
        }
        return admin.getRoleLevel() == AdminRoleLevel.SUPER_ADMIN;
    }

    public Result<?> sendCode(String phone) {
        if (StrUtil.isBlank(phone)) {
            log.warn("[管理员验证码] 手机号为空");
            return Result.fail(AppMessages.AUTH_PHONE_REQUIRED);
        }

        if (com.echo.utils.RegexUtils.isPhoneInvalid(phone)) {
            log.warn("[管理员验证码] 手机号格式不合法 - phone:{}", phone);
            return Result.fail(AppMessages.PHONE_FORMAT_ERROR);
        }

        // 验证码写在管理员自己的键空间里，与用户端验证码互不影响
        String codeKey = RedisConstants.AdminAuth.CODE_KEY + phone;
        String existingCode = stringRedisTemplate.opsForValue().get(codeKey);
        if (StrUtil.isNotBlank(existingCode)) {
            Long ttl = stringRedisTemplate.getExpire(codeKey, TimeUnit.SECONDS);
            if (ttl != null && ttl > CODE_RESEND_INTERVAL_SECONDS) {
                log.warn("[管理员验证码] 距上次发送不足{}秒，剩余:{}秒", CODE_RESEND_INTERVAL_SECONDS, ttl);
                return Result.fail(AppMessages.format(AppMessages.AUTH_CODE_SEND_FREQUENT, Math.ceil(ttl / 60.0)));
            }
        }

        // 只有已绑定管理员的手机号才真正下发，未绑定也返回同一句提示，避免探测号码归属
        Admin admin = adminMapper.selectOne(new QueryWrapper<Admin>().eq("phone", phone));
        if (admin == null) {
            log.warn("[管理员验证码] 手机号未绑定管理员账号，返回统一提示 - phone:{}", phone);
            return Result.ok(AppMessages.AUTH_CODE_SEND_SUCCESS);
        }

        if (admin.getStatus() != null && admin.getStatus() == AdminStatus.DISABLED) {
            log.warn("[管理员验证码] 账号已禁用，返回统一提示 - adminId:{}", admin.getId());
            return Result.ok(AppMessages.AUTH_CODE_SEND_SUCCESS);
        }

        try {
            String code = RandomStringUtils.randomNumeric(6);
            stringRedisTemplate.opsForValue().set(
                    codeKey, code, RedisConstants.AdminAuth.CODE_TTL, TimeUnit.SECONDS);


            return Result.ok(AppMessages.AUTH_CODE_SEND_SUCCESS);
        } catch (Exception e) {
            log.error("[管理员验证码] 下发失败 - phone:{}, error:{}", phone, e.getMessage(), e);
            return Result.fail(AppMessages.AUTH_CODE_SEND_FAIL);
        }
    }

    /**
     * 生成服务端图形验证码（SVG），答案存 Redis 120 秒，登录时一次性核销
     *
     * @return captchaId + data-uri 图片
     */
    public Result<?> createCaptcha() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder answer = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            answer.append(chars.charAt(random.nextInt(chars.length())));
        }
        String captchaId = java.util.UUID.randomUUID().toString().replace("-", "");
        stringRedisTemplate.opsForValue().set(
                RedisConstants.AdminAuth.CAPTCHA_KEY + captchaId,
                answer.toString().toLowerCase(),
                RedisConstants.AdminAuth.CAPTCHA_TTL,
                TimeUnit.SECONDS);

        StringBuilder svg = new StringBuilder(1024);
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"120\" height=\"44\" viewBox=\"0 0 120 44\">");
        svg.append("<rect width=\"120\" height=\"44\" fill=\"#f9f8f4\" rx=\"6\"/>");
        for (int i = 0; i < 4; i++) {
            int x = 14 + i * 25 + random.nextInt(5);
            int y = 30 + random.nextInt(6) - 3;
            int angle = random.nextInt(31) - 15;
            int shade = 40 + random.nextInt(40);
            svg.append("<text x=\"").append(x).append("\" y=\"").append(y)
                    .append("\" font-size=\"24\" font-family=\"Arial, sans-serif\" font-weight=\"bold\" fill=\"rgb(")
                    .append(shade).append(",").append(60 + random.nextInt(30)).append(",").append(shade).append(")\" transform=\"rotate(")
                    .append(angle).append(' ').append(x).append(' ').append(y).append(")\">")
                    .append(answer.charAt(i)).append("</text>");
        }
        for (int i = 0; i < 3; i++) {
            svg.append("<line x1=\"").append(random.nextInt(120)).append("\" y1=\"").append(random.nextInt(44))
                    .append("\" x2=\"").append(random.nextInt(120)).append("\" y2=\"").append(random.nextInt(44))
                    .append("\" stroke=\"rgba(120,140,125,0.35)\" stroke-width=\"1\"/>");
        }
        svg.append("</svg>");

        String image = "data:image/svg+xml;base64," + java.util.Base64.getEncoder()
                .encodeToString(svg.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, Object> data = new HashMap<>();
        data.put("captchaId", captchaId);
        data.put("image", image);
        data.put("expiresIn", RedisConstants.AdminAuth.CAPTCHA_TTL);
        return Result.ok(data);
    }

    public Result<?> login(AdminLoginDTO loginForm) {
        if (loginForm == null) {
            return Result.fail(AppMessages.AUTH_CREDENTIAL_REQUIRED);
        }

        String phone = loginForm.getPhone();
        String password = loginForm.getPassword();
        String code = loginForm.getCode();

        if (StrUtil.isBlank(phone)) {
            return Result.fail(AppMessages.AUTH_PHONE_REQUIRED);
        }

        boolean byPassword = StrUtil.isNotBlank(password);
        if (!byPassword && StrUtil.isBlank(code)) {
            return Result.fail(AppMessages.AUTH_CREDENTIAL_REQUIRED);
        }

        // 凭证按传输原值参与校验，编码与传输层由 HTTPS 负责

        // 防爆破：密码与验证码共用同一个失败计数，任一方式失败都计入
        String failKey = ADMIN_LOGIN_FAIL_KEY + phone;
        if (isAdminLoginLocked(failKey)) {
            log.warn("[管理员登录失败] 尝试次数过多已锁定: {}", phone);
            return Result.fail(AppMessages.AUTH_ACCOUNT_OR_PASSWORD_ERROR);
        }

        // 连续失败达到阈值后强制服务端图形验证码：答案一次性核销，校验失败不消耗密码失败次数
        long failCount = 0L;
        String failCountStr = stringRedisTemplate.opsForValue().get(failKey);
        if (failCountStr != null) {
            try {
                failCount = Long.parseLong(failCountStr);
            } catch (NumberFormatException ignored) {
            }
        }
        if (failCount >= RedisConstants.AdminAuth.CAPTCHA_REQUIRED_AFTER_FAILURES) {
            if (StrUtil.isBlank(loginForm.getCaptchaId()) || StrUtil.isBlank(loginForm.getCaptcha())) {
                return Result.fail("请输入图形验证码");
            }
            long captchaResult = authComponent.consumeCode(
                    RedisConstants.AdminAuth.CAPTCHA_KEY + loginForm.getCaptchaId(),
                    loginForm.getCaptcha().trim().toLowerCase());
            if (captchaResult != 1L) {
                log.warn("[管理员登录失败] 图形验证码错误或已过期 - phone:{}", phone);
                return Result.fail("图形验证码错误或已过期，请刷新后重试");
            }
        }

        Admin admin = adminMapper.selectOne(new QueryWrapper<Admin>().eq("phone", phone));
        if (admin == null) {
            recordAdminLoginFail(failKey);
            log.warn("[管理员登录失败] 手机号不存在: {}", phone);
            return Result.fail(AppMessages.AUTH_ACCOUNT_OR_PASSWORD_ERROR);
        }

        if (admin.getStatus() != null && admin.getStatus() == AdminStatus.DISABLED) {
            recordAdminLoginFail(failKey);
            log.warn("[管理员登录失败] 账号已禁用: {}", phone);
            return Result.fail(AppMessages.USER_ACCOUNT_DISABLED);
        }

        boolean credentialValid;
        boolean weakPassword = false;
        if (byPassword) {
            credentialValid = PasswordEncoder.matches(password, admin.getPassword());
            // 老账号弱密码仅做提示标记，不阻断登录；新密码统一要求 8 位以上
            weakPassword = credentialValid && password.length() < PasswordEncoder.MIN_PASSWORD_LENGTH;
        } else {
            // 验证码原子核销：比对与删除在 Redis Lua 内一次完成
            credentialValid = authComponent.consumeCode(RedisConstants.AdminAuth.CODE_KEY + phone, code) == 1L;
        }

        if (!credentialValid) {
            recordAdminLoginFail(failKey);
            log.warn("[管理员登录失败] {} - adminId:{}, phone:{}",
                    byPassword ? "密码错误" : "验证码错误或已过期", admin.getId(), phone);
            return Result.fail(AppMessages.AUTH_ACCOUNT_OR_PASSWORD_ERROR);
        }

        if (weakPassword) {
            log.info("[管理员登录] 老账号仍使用不足{}位的旧密码，已允许登录并提示改密 - adminId:{}",
                    PasswordEncoder.MIN_PASSWORD_LENGTH, admin.getId());
        }

        // 登录成功：清失败计数（验证码已在核销脚本内删除）
        stringRedisTemplate.delete(failKey);
        stringRedisTemplate.delete(RedisConstants.AdminAuth.CODE_KEY + phone);

        log.info("[管理员登录成功] adminId:{}, 登录方式:{}", admin.getId(), byPassword ? "密码" : "验证码");
        return issueAdminSession(admin, weakPassword);
    }

    /**
     * 判断管理员登录是否已被锁定
     *
     * @param failKey 失败计数键
     * @return true=锁定中
     */
    private boolean isAdminLoginLocked(String failKey) {
        String failCount = stringRedisTemplate.opsForValue().get(failKey);
        if (failCount == null) {
            return false;
        }
        try {
            return Integer.parseInt(failCount) >= LOGIN_FAIL_MAX_ATTEMPTS;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 签发管理员会话
     * <p>
     * 写入登录令牌哈希、签发 CSRF Token，并组装前端判定角色所需的字段。
     *
     * @param admin 已通过凭证校验的管理员
     * @return 登录响应
     */
    private Result<?> issueAdminSession(Admin admin) {
        return issueAdminSession(admin, false);
    }

    private Result<?> issueAdminSession(Admin admin, boolean passwordWeak) {
        String token = UUID.randomUUID().toString().replace("-", "");

        AdminDTO adminDTO = new AdminDTO();
        BeanUtil.copyProperties(admin, adminDTO);

        String tokenKey = LOGIN_ADMIN_KEY + token;
        Map<String, Object> adminMap = BeanUtil.beanToMap(adminDTO, false, true);
        // 将所有值转换为String类型，避免Redis序列化错误
        Map<String, String> stringAdminMap = new HashMap<>();
        adminMap.forEach((key, value) -> {
            if (value != null) {
                stringAdminMap.put(key, value.toString());
            }
        });
        stringRedisTemplate.opsForHash().putAll(tokenKey, stringAdminMap);
        stringRedisTemplate.expire(tokenKey, LOGIN_ADMIN_TTL, TimeUnit.SECONDS);

        log.info("[管理员登录成功] adminId:{}, phone:{}, token:{}..., roleLevel:{}",
                admin.getId(), admin.getPhone(), maskLoginToken(token), admin.getRoleLevel());

        //返回token + 管理员基本信息（供前端判断角色权限）
        Map<String, Object> loginResult = new HashMap<>();
        loginResult.put("token", token);
        loginResult.put("adminId", admin.getId());
        loginResult.put("name", admin.getName());
        loginResult.put("phone", admin.getPhone());
        loginResult.put("roleLevel", admin.getRoleLevel());
        loginResult.put("isSuperAdmin", admin.getRoleLevel() != null && admin.getRoleLevel() == AdminRoleLevel.SUPER_ADMIN);
        // 老账号弱密码提示位：仅用于前端引导改密，不阻断登录
        loginResult.put("passwordWeak", passwordWeak);

        String csrfToken = csrfTokenUtil.generateToken(
                com.echo.utils.CsrfTokenUtil.SubjectRole.ADMIN, admin.getId());
        loginResult.put("csrfToken", csrfToken);
        log.info("[管理员登录] CSRF Token已生成 - adminId:{}, token:{}...", admin.getId(), csrfToken.substring(0, 8));

        return Result.ok(loginResult);
    }

    /**
     * 令牌日志脱敏：保留前 8 位
     */
    private String maskLoginToken(String token) {
        return token != null && token.length() > 8 ? token.substring(0, 8) : token;
    }

    public Result<?> logout() {
        AdminDTO admin = UserHolder.getAdmin();
        if (admin == null) {
            return Result.fail(AppMessages.AUTH_NOT_LOGGED_IN);
        }

        String token = UserHolder.getToken();
        if (StrUtil.isNotBlank(token)) {
            String tokenKey = LOGIN_ADMIN_KEY + token;
            stringRedisTemplate.delete(tokenKey);
            log.info("[管理员登出成功] adminId:{}, token:{}", admin.getId(), token);
        }

        csrfTokenUtil.clearToken(com.echo.utils.CsrfTokenUtil.SubjectRole.ADMIN, admin.getId());
        log.info("[管理员登出] CSRF Token已清理 - adminId:{}", admin.getId());

        return Result.ok(AppMessages.AUTH_LOGOUT_SUCCESS);
    }

    public Result<?> sendPasswordCode() {
        AdminDTO admin = UserHolder.getAdmin();
        if (admin == null) {
            return Result.fail(AppMessages.AUTH_NOT_LOGGED_IN);
        }

        String phone = admin.getPhone();
        if (StrUtil.isBlank(phone)) {
            log.warn("[管理员修改密码] 手机号为空");
            return Result.fail(AppMessages.AUTH_CODE_SEND_FAIL);
        }

        String rateKey = RedisConstants.AdminAuth.PASSWORD_CODE_RATE_LIMIT_KEY + phone;
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(
                rateKey, "1", RedisConstants.AdminAuth.PASSWORD_CODE_RATE_LIMIT_TTL, TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(acquired)) {
            log.warn("[管理员密码重置验证码] 发送过于频繁，phone:{}", phone.substring(0, 3) + "****" + phone.substring(7));
            return Result.fail("发送过于频繁，请60秒后再试");
        }

        String codeKey = RedisConstants.AdminAuth.PASSWORD_CODE_KEY + phone;
        try {
            String code = RandomStringUtils.randomNumeric(6);
            stringRedisTemplate.opsForValue().set(codeKey, code, RedisConstants.AdminAuth.PASSWORD_CODE_TTL, TimeUnit.SECONDS);
            stringRedisTemplate.delete(RedisConstants.AdminAuth.PASSWORD_CODE_FAIL_KEY + phone);

            // 不在日志中输出明文验证码（生产环境模拟短信也应避免落盘验证码）
            log.info("[管理员密码重置验证码] 发送成功，phone:{}", phone.substring(0, 3) + "****" + phone.substring(7));

            return Result.ok(AppMessages.PASSWORD_CODE_SEND_SUCCESS);
        } catch (Exception e) {
            log.error("[管理员密码重置验证码] 发送失败，phone:{}, error:{}", phone, e.getMessage(), e);
            return Result.fail(AppMessages.AUTH_CODE_SEND_FAIL);
        }
    }

    public Result<?> changePassword(AdminChangePasswordDTO dto) {
        AdminDTO admin = UserHolder.getAdmin();
        if (admin == null) {
            return Result.fail(AppMessages.AUTH_NOT_LOGGED_IN);
        }

        if (StrUtil.isBlank(dto.getOldPassword()) || StrUtil.isBlank(dto.getNewPassword())) {
            return Result.fail(AppMessages.PASSWORD_EMPTY);
        }

        String oldPassword = dto.getOldPassword();
        String newPassword = dto.getNewPassword();

        Admin currentAdmin = adminMapper.selectById(admin.getId());
        if (currentAdmin == null) {
            log.error("[管理员修改密码] 管理员不存在，adminId:{}", admin.getId());
            return Result.fail(AppMessages.SYSTEM_BUSY);
        }

        if (!PasswordEncoder.matches(oldPassword, currentAdmin.getPassword())) {
            log.warn("[管理员修改密码] 旧密码错误，adminId:{}", admin.getId());
            return Result.fail(AppMessages.PASSWORD_OLD_ERROR);
        }

        if (java.util.Objects.equals(oldPassword, newPassword)) {
            log.warn("[管理员修改密码] 新旧密码相同，adminId:{}", admin.getId());
            return Result.fail(AppMessages.PASSWORD_SAME_AS_OLD);
        }

        // 新密码强度预校验（与用户改密一致：8-128位），在 BCrypt encode 前给出明确错误提示
        if (newPassword.length() < PasswordEncoder.MIN_PASSWORD_LENGTH
                || newPassword.length() > PasswordEncoder.MAX_PASSWORD_LENGTH) {
            return Result.fail("密码长度需为" + PasswordEncoder.MIN_PASSWORD_LENGTH + "-" + PasswordEncoder.MAX_PASSWORD_LENGTH + "位");
        }

        // 验证码必填校验 + 连续失败作废（防暴力破解6位验证码）
        if (StrUtil.isBlank(dto.getCode())) {
            return Result.fail("请输入验证码");
        }
        String phone = admin.getPhone();
        if (StrUtil.isBlank(phone)) {
            return Result.fail(AppMessages.AUTH_CODE_SEND_FAIL);
        }
        String codeKey = RedisConstants.AdminAuth.PASSWORD_CODE_KEY + phone;
        String failKey = RedisConstants.AdminAuth.PASSWORD_CODE_FAIL_KEY + phone;
        // 原子核销：比对与删除在 Redis Lua 内一次完成，避免并发改密重复使用同一验证码
        long consumeResult = authComponent.consumeCode(codeKey, dto.getCode());
        if (consumeResult == -1L) {
            return Result.fail("验证码已过期，请重新获取");
        }
        if (consumeResult == 0L) {
            Long fails = stringRedisTemplate.opsForValue().increment(failKey);
            stringRedisTemplate.expire(failKey, RedisConstants.AdminAuth.PASSWORD_CODE_TTL, TimeUnit.SECONDS);
            if (fails != null && fails >= RedisConstants.AdminAuth.PASSWORD_CODE_MAX_FAIL) {
                stringRedisTemplate.delete(codeKey);
                stringRedisTemplate.delete(failKey);
                log.warn("[管理员修改密码] 验证码连续错误达上限，已作废，adminId:{}", admin.getId());
                return Result.fail("验证码错误次数过多，请重新获取验证码");
            }
            log.warn("[管理员修改密码] 验证码错误，adminId:{}", admin.getId());
            return Result.fail(AppMessages.AUTH_CODE_INCORRECT);
        }
        stringRedisTemplate.delete(failKey);

        try {
            String encodedPassword = PasswordEncoder.encode(newPassword);
            currentAdmin.setPassword(encodedPassword);
            currentAdmin.setUpdateTime(LocalDateTime.now());

            adminMapper.updateById(currentAdmin);

            String token = UserHolder.getToken();
            if (StrUtil.isNotBlank(token)) {
                String tokenKey = LOGIN_ADMIN_KEY + token;
                stringRedisTemplate.delete(tokenKey);
                log.info("[管理员修改密码] 已清除登录token，需要重新登录");
            }
            if (csrfTokenUtil != null) {
                try {
                    csrfTokenUtil.clearToken(com.echo.utils.CsrfTokenUtil.SubjectRole.ADMIN, admin.getId());
                } catch (Exception csrfEx) {
                    log.warn("[管理员修改密码] 清理CSRF Token失败: {}", csrfEx.getMessage());
                }
            }

            log.info("[管理员修改密码] 成功，adminId:{}, phone:{}", admin.getId(), admin.getPhone());
            return Result.ok(AppMessages.PASSWORD_CHANGE_SUCCESS);
        } catch (Exception e) {
            log.error("[管理员修改密码] 失败，adminId:{}, error:{}", admin.getId(), e.getMessage(), e);
            return Result.fail(AppMessages.PASSWORD_CHANGE_FAIL);
        }
    }

    public Result<?> getAdminInfo() {
        AdminDTO admin = UserHolder.getAdmin();
        if (admin == null) {
            return Result.fail(AppMessages.AUTH_NOT_LOGGED_IN);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("id", admin.getId());
        result.put("userId", admin.getUserId());
        result.put("name", admin.getName());
        result.put("phone", admin.getPhone());
        result.put("roleLevel", admin.getRoleLevel());
        result.put("status", admin.getStatus());

        log.debug("[管理] 获取当前管理员信息，adminId:{}", admin.getId());
        return Result.ok(result);
    }

    public Result<?> initSuperAdminPassword(boolean authorizedByBootstrap) {
        try {
            if (!authorizedByBootstrap && !isSuperAdmin()) {
                log.warn("[初始化] 非超级管理员尝试重置超管密码，操作被拒绝");
                return Result.fail(AppMessages.PERMISSION_SUPER_ADMIN_ONLY);
            }

            Admin superAdmin = adminMapper.selectOne(new QueryWrapper<Admin>()
                    .eq("role_level", AdminRoleLevel.SUPER_ADMIN.getCode())
                    .orderByAsc("id")
                    .last("LIMIT 1"));
            if (superAdmin == null) {
                log.warn("[初始化] 库中不存在超级管理员账号，无法重置");
                return Result.fail(AppMessages.ADMIN_SUPER_ADMIN_NOT_EXIST);
            }

            String rawPassword = generateTemporaryPassword();
            superAdmin.setPassword(PasswordEncoder.encode(rawPassword));
            superAdmin.setStatus(AdminStatus.NORMAL);
            superAdmin.setUpdateTime(LocalDateTime.now());
            adminMapper.updateById(superAdmin);

            // 密码已变更：清掉该管理员的登录令牌与失败计数，强制重新认证
            stringRedisTemplate.delete(ADMIN_LOGIN_FAIL_KEY + superAdmin.getPhone());
            csrfTokenUtil.clearToken(
                    com.echo.utils.CsrfTokenUtil.SubjectRole.ADMIN, superAdmin.getId());

            log.warn("[初始化] 超级管理员密码已重置 - adminId:{}, phone:{}, 授权来源:{}",
                    superAdmin.getId(), superAdmin.getPhone(),
                    authorizedByBootstrap ? "引导令牌" : "已登录超管");

            // 临时密码只在本次响应中出现一次，服务端不留明文
            Map<String, Object> data = new HashMap<>();
            data.put("adminId", superAdmin.getId());
            data.put("phone", superAdmin.getPhone());
            data.put("temporaryPassword", rawPassword);
            data.put("notice", "临时密码仅在本次响应中返回，请登录后立即修改");

            return Result.ok(data);
        } catch (Exception e) {
            log.error("[初始化] 更新超级管理员密码失败，error:{}", e.getMessage(), e);
            return Result.fail(AppMessages.PASSWORD_UPDATE_FAIL_PREFIX + e.getMessage());
        }
    }

    /**
     * 生成临时密码
     * <p>
     * 12 位，同时包含大写字母、小写字母、数字与符号，满足
     * {@link PasswordEncoder} 的长度与强度规则，避免重置出来的密码本身不合规。
     *
     * @return 临时密码明文
     */
    private String generateTemporaryPassword() {
        String upper = RandomStringUtils.random(3, 65, 90, false, false);
        String lower = RandomStringUtils.random(5, 97, 122, false, false);
        String digits = RandomStringUtils.random(3, 48, 57, false, false);
        String symbols = "@#%&*";
        String seed = upper + lower + digits + symbols.charAt(java.util.concurrent.ThreadLocalRandom.current().nextInt(symbols.length()));

        char[] chars = seed.toCharArray();
        java.util.concurrent.ThreadLocalRandom random = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = chars.length - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            char tmp = chars[i];
            chars[i] = chars[j];
            chars[j] = tmp;
        }
        return new String(chars);
    }

    // ==================== 演出管理 ====================


    private void recordAdminLoginFail(String failKey) {
        try {
            stringRedisTemplate.execute(
                    atomicCounterScript,
                    java.util.Collections.singletonList(failKey),
                    String.valueOf(LOGIN_FAIL_LOCK_TTL)
            );
        } catch (Exception e) {
            log.warn("[管理员登录失败计数] 原子计数器异常:{}", e.getMessage());
        }
    }
}
