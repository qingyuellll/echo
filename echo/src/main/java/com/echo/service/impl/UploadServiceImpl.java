package com.echo.service.impl;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.echo.constants.AppMessages;
import com.echo.dto.Result;
import com.echo.service.IUploadService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;


/**
 * 文件上传服务实现类
 *
 * @author tulip
 */
@Slf4j
@Service
public class UploadServiceImpl implements IUploadService {

    /**
     * 图片根目录：写入路径与静态资源映射（MvConfig 的 /ssn/imgs/**）共用同一配置，
     * 本地开发与容器部署统一由 echo.upload.image-root 指定
     */
    @Value("${echo.upload.image-root}")
    private String imageRoot;

    /**
     * 允许的图片Content-Type白名单
     */
    private static final Set<String> ALLOWED_CONTENT_TYPES = new HashSet<>(Arrays.asList(
            "image/jpeg",
            "image/png",
            "image/gif",
            "image/webp"
    ));

    /**
     * 允许的文件扩展名白名单
     */
    private static final Set<String> ALLOWED_EXTENSIONS = new HashSet<>(Arrays.asList(
            "jpg", "jpeg", "png", "gif", "webp"
    ));

    /**
     * 最大文件大小限制：10MB
     */
    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024;

    /**
     * 上传博客图片（含完整安全校验）
     * <p>
     * 处理流程：
     * 1. 文件非空校验
     * 2. 文件大小校验（≤10MB）
     * 3. Content-Type白名单校验
     * 4. 扩展名白名单校验（防双扩展名攻击）
     * 5. 路径遍历攻击检测
     * 6. 生成唯一文件名（UUID + 原始扩展名）
     * 7. 按 hash 值计算分片存储目录
     * 8. 创建目录（如不存在）
     * 9. 保存文件到目标路径
     *
     * @param image 上传的图片文件
     * @param userId 用户ID（用于审计日志）
     * @return 文件名（包含相对路径，如 /blogs/a/b/uuid.png）
     */
    @Override
    public Result<?> uploadImage(MultipartFile image, Long userId) {
        try {
            // ==================== 安全校验开始 ====================

            // 1. 文件非空校验
            if (image == null || image.isEmpty()) {
                log.warn("[上传失败] 文件为空, userId:{}", userId);
                return Result.fail(AppMessages.UPLOAD_FILE_EMPTY);
            }

            String originalFilename = image.getOriginalFilename();
            log.info("[文件上传] 接收博客图片，userId:{}, 原始文件名:{}, 大小:{}bytes, Content-Type:{}",
                    userId,
                    originalFilename,
                    image.getSize(),
                    image.getContentType());

            // 2. 文件大小校验（≤10MB）
            if (image.getSize() > MAX_FILE_SIZE) {
                log.warn("[上传失败] 文件过大，size:{}bytes, 限制:{}MB",
                        image.getSize(), MAX_FILE_SIZE / (1024 * 1024));
                return Result.fail(AppMessages.format(AppMessages.UPLOAD_FILE_SIZE_EXCEED, MAX_FILE_SIZE / (1024 * 1024) + "MB"));
            }

            // 3. Content-Type白名单校验
            String contentType = image.getContentType();
            if (contentType == null || !ALLOWED_CONTENT_TYPES.contains(contentType.toLowerCase())) {
                log.warn("[上传失败] 不支持的文件类型，contentType:{}", contentType);
                return Result.fail(AppMessages.UPLOAD_FILE_FORMAT_INVALID);
            }

            // 4. 扩展名白名单校验（防双扩展名攻击）
            if (originalFilename == null || originalFilename.trim().isEmpty()) {
                log.warn("[上传失败] 原始文件名为空");
                return Result.fail(AppMessages.UPLOAD_FILENAME_EMPTY);
            }

            String extension = StrUtil.subAfter(originalFilename, ".", true);
            if (extension == null || !ALLOWED_EXTENSIONS.contains(extension.toLowerCase())) {
                log.warn("[上传失败] 不支持的文件扩展名，extension:{}", extension);
                return Result.fail(AppMessages.UPLOAD_FILE_FORMAT_INVALID);
            }

            // 5. 路径遍历攻击检测（检查原始文件名是否包含../或..\\）
            if (containsPathTraversal(originalFilename)) {
                log.warn("[上传失败] 检测到路径遍历攻击尝试，filename:{}", originalFilename);
                return Result.fail(AppMessages.UPLOAD_FILENAME_INVALID);
            }

            // 6. 文件魔数校验（防止伪装扩展名/Content-Type 的非图片文件）
            if (!isValidImageMagic(image)) {
                log.warn("[上传失败] 文件内容不是合法图片，filename:{}, contentType:{}", originalFilename, contentType);
                return Result.fail(AppMessages.UPLOAD_FILE_FORMAT_INVALID);
            }

            // ==================== 安全校验结束，开始保存文件 ====================

            String fileName = createNewFileName(originalFilename);
            image.transferTo(new File(imageRoot, fileName));

            log.info("[上传成功] 文件已保存，userId:{}, fileName:{}, 大小:{}bytes, 类型:{}",
                    userId,
                    fileName,
                    image.getSize(),
                    contentType);

            String accessUrl = "/ssn/imgs" + fileName;
            log.info("[上传成功] 访问URL:{}", accessUrl);

            return Result.ok(accessUrl);

        } catch (IOException e) {
            log.error("[上传失败] 文件保存异常，error:{}", e.getMessage(), e);
            throw new com.echo.exception.BusinessException(
                    AppMessages.FILE_UPLOAD_FAIL,
                    org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR,
                    e);
        }
    }

    /**
     * 上传用户头像
     * <p>
     * 处理流程：
     * 1. 文件非空校验
     * 2. 文件大小校验（≤5MB，比博客图片更严格）
     * 3. Content-Type白名单校验
     * 4. 扩展名白名单校验
     * 5. 路径遍历攻击检测
     * 6. 生成唯一文件名（UUID）
     * 7. 存储到avatars目录
     * 8. 返回相对路径
     *
     * @param avatarFile 头像图片文件
     * @param userId 用户ID（用于日志记录）
     * @return 头像路径（如 /avatars/uuid.jpg）
     */
    @Override
    public Result<?> uploadAvatar(MultipartFile avatarFile, Long userId) {
        try {
            // 1. 文件非空校验
            if (avatarFile == null || avatarFile.isEmpty()) {
                log.warn("[头像上传失败] 文件为空");
                return Result.fail(AppMessages.UPLOAD_FILE_EMPTY);
            }

            String originalFilename = avatarFile.getOriginalFilename();
            log.debug("[头像上传] 接收文件，userId:{}, 原始文件名:{}, 大小:{}bytes, Content-Type:{}",
                    userId,
                    originalFilename,
                    avatarFile.getSize(),
                    avatarFile.getContentType());

            // 2. 文件大小校验（≤5MB，头像不需要太大）
            long MAX_AVATAR_SIZE = 5 * 1024 * 1024;
            if (avatarFile.getSize() > MAX_AVATAR_SIZE) {
                log.warn("[头像上传失败] 文件过大，size:{}bytes, 限制:5MB",
                        avatarFile.getSize());
                return Result.fail(AppMessages.UPLOAD_AVATAR_SIZE_EXCEED);
            }

            // 3. Content-Type白名单校验
            String contentType = avatarFile.getContentType();
            if (contentType == null || !ALLOWED_CONTENT_TYPES.contains(contentType.toLowerCase())) {
                log.warn("[头像上传失败] 不支持的文件类型，contentType:{}", contentType);
                return Result.fail(AppMessages.UPLOAD_FILE_FORMAT_INVALID);
            }

            // 4. 扩展名白名单校验
            if (originalFilename == null || originalFilename.trim().isEmpty()) {
                log.warn("[头像上传失败] 原始文件名为空");
                return Result.fail(AppMessages.UPLOAD_FILENAME_EMPTY);
            }

            String extension = StrUtil.subAfter(originalFilename, ".", true);
            if (extension == null || !ALLOWED_EXTENSIONS.contains(extension.toLowerCase())) {
                log.warn("[头像上传失败] 不支持的文件扩展名，extension:{}", extension);
                return Result.fail(AppMessages.UPLOAD_FILE_FORMAT_INVALID);
            }

            // 5. 路径遍历攻击检测
            if (containsPathTraversal(originalFilename)) {
                log.warn("[头像上传失败] 检测到路径遍历攻击尝试，filename:{}", originalFilename);
                return Result.fail(AppMessages.UPLOAD_FILENAME_INVALID);
            }

            // 6. 文件魔数校验（防止伪装扩展名/Content-Type 的非图片文件）
            if (!isValidImageMagic(avatarFile)) {
                log.warn("[头像上传失败] 文件内容不是合法图片，filename:{}, contentType:{}", originalFilename, contentType);
                return Result.fail(AppMessages.UPLOAD_FILE_FORMAT_INVALID);
            }

            // 7. 生成唯一文件名并保存到avatars目录
            String suffix = StrUtil.subAfter(originalFilename, ".", true);
            String name = UUID.randomUUID().toString().substring(0, 8); // 简短UUID

            File avatarsDir = new File(imageRoot, "/avatars");
            if (!avatarsDir.exists() && !avatarsDir.mkdirs()) {
                log.warn("[创建目录失败] 头像存储目录创建失败，path:{}", avatarsDir.getAbsolutePath());
            }

            String fileName = "/avatars/" + name + "." + suffix;
            avatarFile.transferTo(new File(imageRoot, fileName));

            log.info("[头像上传成功] userId:{}, fileName:{}, 大小:{}bytes, 类型:{}",
                    userId,
                    fileName,
                    avatarFile.getSize(),
                    avatarFile.getContentType());

            String accessUrl = "/ssn/imgs" + fileName;
            log.info("[头像上传成功] 访问URL:{}", accessUrl);

            return Result.ok(accessUrl);

        } catch (IOException e) {
            log.error("[头像上传失败] 文件保存异常，userId:{}, error:{}", userId, e.getMessage(), e);
            throw new com.echo.exception.BusinessException(
                    AppMessages.FILE_UPLOAD_FAIL,
                    org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR,
                    e);
        }
    }

    /**
     * 读取文件头前 12 字节校验图片魔数：JPEG(FF D8 FF)、PNG(89 50 4E 47)、GIF(GIF8)、WEBP(RIFF....WEBP)
     */
    private boolean isValidImageMagic(MultipartFile file) {
        try (java.io.InputStream in = file.getInputStream()) {
            byte[] header = in.readNBytes(12);
            if (header.length < 4) {
                return false;
            }
            if ((header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8 && (header[2] & 0xFF) == 0xFF) {
                return true; // JPEG
            }
            if ((header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G') {
                return true; // PNG
            }
            if (header[0] == 'G' && header[1] == 'I' && header[2] == 'F' && header[3] == '8') {
                return true; // GIF
            }
            return header.length >= 12
                    && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                    && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P';
        } catch (Exception e) {
            log.warn("[上传校验] 读取文件头失败，error:{}", e.getMessage());
            return false;
        }
    }

    /**
     * 检测字符串是否包含路径遍历攻击特征
     * <p>
     * 检测规则：
     * - 包含 "../" 或 "..\\" （Unix/Windows路径遍历）
     * - 以 ".." 开头
     * - 包含绝对路径前缀（如 / 或 C:）
     *
     * @param str 待检测字符串
     * @return true=包含路径遍历特征，false=安全
     */
    private boolean containsPathTraversal(String str) {
        if (str == null) return false;

        String lowerStr = str.toLowerCase();

        return lowerStr.contains("../")
                || lowerStr.contains("..\\")
                || lowerStr.startsWith("..")
                || lowerStr.startsWith("/")
                || lowerStr.startsWith("\\")
                || (lowerStr.length() > 2 && lowerStr.charAt(1) == ':');
    }

    /**
     * 生成唯一文件名（含分片存储路径）
     * <p>
     * 命名规则：
     * - 文件名：UUID 随机生成（防止冲突和遍历攻击）
     * - 扩展名：保留原始扩展名（已通过白名单校验）
     * - 存储路径：/blogs/{hash低4位}/{hash高4位}/{uuid}.{ext}
     * <p>
     * 分片存储优势：
     * - 避免单目录下文件过多导致文件系统性能下降
     * - 分布均匀，每个子目录最多 256 个文件
     * - 提高文件检索效率
     *
     * @param originalFilename 原始文件名（已通过安全校验）
     * @return 包含路径的新文件名
     */
    private String createNewFileName(String originalFilename) {
        String suffix = StrUtil.subAfter(originalFilename, ".", true);
        String name = UUID.randomUUID().toString();
        int hash = name.hashCode();
        int d1 = hash & 0xF;
        int d2 = (hash >> 4) & 0xF;

        File dir = new File(imageRoot, StrUtil.format("/blogs/{}/{}", d1, d2));
        if (!dir.exists() && !dir.mkdirs()) {
            log.warn("[创建目录失败] 存储目录创建失败，path:{}", dir.getAbsolutePath());
        }

        return StrUtil.format("/blogs/{}/{}/{}.{}", d1, d2, name, suffix);
    }
}
