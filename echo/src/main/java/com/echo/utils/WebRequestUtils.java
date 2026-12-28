package com.echo.utils;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.servlet.http.HttpServletRequest;

/**
 * Web 请求信息工具类
 *
 * @author echo
 */
@Slf4j
public final class WebRequestUtils {

    private WebRequestUtils() {
    }

    /**
     * 获取客户端真实 IP（依次读取 X-Forwarded-For、X-Real-IP、RemoteAddr）
     */
    public static String getClientIp() {
        try {
            ServletRequestAttributes attrs =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                HttpServletRequest request = attrs.getRequest();
                String ip = request.getHeader("X-Forwarded-For");
                if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
                    ip = request.getHeader("X-Real-IP");
                }
                if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
                    ip = request.getRemoteAddr();
                }
                return ip != null ? ip : "unknown";
            }
        } catch (Exception e) {
            log.warn("[IP获取] 获取客户端IP失败", e);
        }
        return "unknown";
    }
}
