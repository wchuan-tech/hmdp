package com.xiangli.modules.ai.multimodal;

import com.xiangli.config.UploadProperties;
import com.xiangli.modules.user.dto.UserDTO;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeTypeUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Resolves only the caller's sanitized blog uploads into bounded model media. */
@Component
public class AiImageAttachmentService {
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;
    private static final Pattern FILE_NAME = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(jpg|png)");
    private final UploadProperties uploadProperties;

    public AiImageAttachmentService(UploadProperties uploadProperties) {
        this.uploadProperties = uploadProperties;
    }

    public List<Media> resolve(List<String> urls, UserDTO user) {
        if (urls == null || urls.isEmpty()) return List.of();
        if (user == null || user.getId() == null) {
            throw new IllegalArgumentException("请登录后使用图片理解");
        }
        if (urls.size() > 3) throw new IllegalArgumentException("每次最多附带 3 张图片");

        String owner = "u" + user.getId();
        try {
            Path root = Path.of(uploadProperties.getUploadDir()).toRealPath();
            Path ownerDir = root.resolve("blogs").resolve(owner).toRealPath();
            if (!ownerDir.startsWith(root) || !Files.isDirectory(ownerDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("图片地址无效");
            }
            List<Media> media = new ArrayList<>(urls.size());
            for (String url : urls) {
                if (url == null || !(url.startsWith("/blogs/" + owner + "/"))) {
                    throw new IllegalArgumentException("只能使用本人上传的图片");
                }
                String name = url.substring(("/blogs/" + owner + "/").length());
                if (!FILE_NAME.matcher(name).matches()) throw new IllegalArgumentException("图片地址无效");
                Path file = ownerDir.resolve(name).normalize();
                if (!file.getParent().equals(ownerDir) || Files.isSymbolicLink(file)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("图片不存在");
                }
                long size = Files.size(file);
                if (size <= 0 || size > MAX_IMAGE_BYTES) throw new IllegalArgumentException("图片大小超限");
                byte[] bytes = Files.readAllBytes(file);
                String mime = name.endsWith(".png") ? MimeTypeUtils.IMAGE_PNG_VALUE : MimeTypeUtils.IMAGE_JPEG_VALUE;
                media.add(new Media(MimeTypeUtils.parseMimeType(mime), new ByteArrayResource(bytes) {
                    @Override public String getFilename() { return name; }
                }));
            }
            return List.copyOf(media);
        } catch (IOException | java.nio.file.InvalidPathException e) {
            throw new IllegalArgumentException("图片读取失败", e);
        }
    }
}
