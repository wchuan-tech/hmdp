package com.xiangli.modules.shop.controller;

import com.xiangli.common.context.UserHolder;
import com.xiangli.common.result.Result;
import com.xiangli.config.UploadProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

@Slf4j
@RestController
@RequestMapping("upload")
@RequiredArgsConstructor
public class UploadController {
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final long MAX_PIXELS = 12_000_000;
    private static final Pattern FILE_NAME = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.](jpg|png)");
    private final Semaphore decoders = new Semaphore(2);
    private final UploadProperties uploadProperties;

    @PostMapping("blog")
    public Result uploadImage(@RequestParam("file") MultipartFile image) {
        if (UserHolder.getUser() == null) return Result.fail("请先登录后上传图片");
        if (image.isEmpty() || image.getSize() > MAX_BYTES) {
            return Result.fail("图片不能为空或超过 5 MB");
        }
        String format = expectedFormat(image);
        if (format == null) {
            return Result.fail("仅支持 JPEG 和 PNG 图片");
        }
        if (!decoders.tryAcquire()) {
            return Result.fail("图片处理繁忙，请稍后重试");
        }
        try {
            BufferedImage pixels = decode(image, format);
            if (pixels == null) {
                return Result.fail("图片内容无效或尺寸超限");
            }
            String owner = ownerDirectory();
            Path dir = userDirectory(owner);
            if (Files.getFileStore(dir).getUsableSpace() - MAX_BYTES < uploadProperties.getUploadReserveBytes()) {
                return Result.fail("图片存储空间不足");
            }
            // 仅发布重新编码的像素，不保留原文件中的附加数据、元数据或用户文件名。
            Path temp = Files.createTempFile(dir, "image-", ".tmp");
            try {
                if (!ImageIO.write(pixels, format, temp.toFile()) || Files.size(temp) > MAX_BYTES) {
                    return Result.fail("图片编码失败或超过 5 MB");
                }
                String name = UUID.randomUUID() + ("png".equals(format) ? ".png" : ".jpg");
                Files.move(temp, dir.resolve(name));
                return Result.ok("/blogs/" + owner + "/" + name);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            log.warn("图片处理失败，异常类型 {}", e.getClass().getSimpleName());
            return Result.fail("图片处理失败");
        } finally {
            decoders.release();
        }
    }

    private static String expectedFormat(MultipartFile image) {
        String name = image.getOriginalFilename();
        if (name == null) return null;
        name = name.toLowerCase(Locale.ROOT);
        if (name.endsWith(".png") && "image/png".equalsIgnoreCase(image.getContentType())) return "png";
        if ((name.endsWith(".jpg") || name.endsWith(".jpeg"))
                && "image/jpeg".equalsIgnoreCase(image.getContentType())) return "jpeg";
        return null;
    }

    private static BufferedImage decode(MultipartFile image, String format) throws IOException {
        try (var input = image.getInputStream(); var stream = new MemoryCacheImageInputStream(input)) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                if (!format.equalsIgnoreCase(reader.getFormatName())) return null;
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > 8192 || height > 8192
                        || (long) width * height > MAX_PIXELS) return null;
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    @PostMapping("/blog/delete")
    public Result deleteBlogImg(@RequestParam("name") String filename) {
        if (UserHolder.getUser() == null) return Result.fail("请先登录后删除图片");
        String owner = ownerDirectory();
        String prefix = "/blogs/" + owner + "/";
        if (!filename.startsWith(prefix)) return Result.fail("图片不存在");
        String name = filename.substring(prefix.length());
        if (!FILE_NAME.matcher(name).matches()) return Result.fail("图片不存在");
        try {
            Path file = userDirectory(owner).resolve(name);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return Result.fail("图片不存在");
            Files.delete(file);
            return Result.ok();
        } catch (IOException e) {
            return Result.fail("图片删除失败");
        }
    }

    private static String ownerDirectory() {
        return "u" + UserHolder.getUser().getId();
    }

    private Path userDirectory(String owner) throws IOException {
        Path root = Files.createDirectories(Path.of(uploadProperties.getUploadDir())).toRealPath();
        Path blogs = safeChild(root, "blogs");
        return safeChild(blogs, owner);
    }

    private static Path safeChild(Path parent, String name) throws IOException {
        Path path = parent.resolve(name);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(path);
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path)) {
            throw new IOException("图片目录无效");
        }
        return path;
    }
}
