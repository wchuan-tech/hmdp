package com.xiangli.infrastructure.amap;

import com.xiangli.modules.user.entity.User;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.shop.entity.Shop;
import lombok.extern.slf4j.Slf4j;
import com.xiangli.config.UploadProperties;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把高德图床上的店铺图片下载到本地 nginx 目录，并把 {@code images} 改写成
 * {@code /imgs/shops/xxx.jpg} 形式。
 * <p>
 * 下载失败不会让整次同步失败：该张图片保留高德原始 URL，前端仍能显示。
 * 单张限制 8MB，小于 1KB 的文件视为占位图直接丢弃。
 */
@Slf4j
@Component
public class ShopImageDownloader {

    private static final int MAX_IMAGES_PER_SHOP = 3;
    private static final long MAX_IMAGE_BYTES = 8L * 1024 * 1024;
    private static final long MIN_IMAGE_BYTES = 1024L;
    private static final int THREADS = 6;
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp", "gif");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Resource
    private UploadProperties uploadProperties;

    /**
     * @param shops 待处理的店铺，方法会直接改写其 images 字段
     * @return 成功下载的图片数量
     */
    public int download(List<Shop> shops) {
        if (shops == null || shops.isEmpty()) {
            return 0;
        }
        Path directory = Paths.get(uploadProperties.getUploadDir()).resolve("shops");
        try {
            Files.createDirectories(directory);
        } catch (Exception e) {
            log.warn("创建店铺图片目录失败 {}：{}", directory, e.getMessage());
            return 0;
        }

        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threadFactory = task -> {
            Thread thread = new Thread(task, "shop-image-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(THREADS, shops.size()), threadFactory);
        List<Future<Integer>> futures = new ArrayList<>(shops.size());
        try {
            for (Shop shop : shops) {
                futures.add(pool.submit(() -> downloadShop(shop, directory)));
            }
        } finally {
            pool.shutdown();
        }

        int downloaded = 0;
        for (Future<Integer> future : futures) {
            try {
                downloaded += future.get(120, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("等待图片下载任务结束失败：{}", e.getMessage());
            }
        }
        return downloaded;
    }

    private int downloadShop(Shop shop, Path directory) {
        if (shop == null || StrUtil.isBlank(shop.getImages())) {
            return 0;
        }
        String[] urls = shop.getImages().split(",");
        List<String> images = new ArrayList<>(urls.length);
        int downloaded = 0;
        for (String rawUrl : urls) {
            String url = rawUrl.trim();
            if (url.isEmpty()) {
                continue;
            }
            if (images.size() >= MAX_IMAGES_PER_SHOP) {
                break;
            }
            if (!isRemote(url)) {
                images.add(url);
                continue;
            }
            String fileName = UUID.randomUUID().toString().replace("-", "") + "." + extension(url);
            Path target = directory.resolve(fileName);
            if (downloadOne(url, target)) {
                images.add("/imgs/shops/" + fileName);
                downloaded++;
            } else {
                images.add(url);
            }
        }
        shop.setImages(String.join(",", images));
        return downloaded;
    }

    private boolean downloadOne(String url, Path target) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/124.0 Safari/537.36")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                response.body().close();
                return false;
            }
            String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            if (!contentType.startsWith("image/")) {
                response.body().close();
                return false;
            }
            try (InputStream in = response.body()) {
                copyBounded(in, target, MAX_IMAGE_BYTES);
            }
            long size = Files.size(target);
            if (size < MIN_IMAGE_BYTES || size > MAX_IMAGE_BYTES) {
                Files.deleteIfExists(target);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.debug("店铺图片下载失败 {}：{}", url, e.getMessage());
            try {
                Files.deleteIfExists(target);
            } catch (Exception ignored) {
                // 清理失败不影响主流程
            }
            return false;
        }
    }

    /** Stop while streaming so an oversized upstream response cannot fill the upload volume. */
    private static void copyBounded(InputStream input, Path target, long maxBytes) throws java.io.IOException {
        byte[] buffer = new byte[8192];
        long copied = 0;
        try (var output = Files.newOutputStream(target)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                copied += read;
                if (copied > maxBytes) {
                    throw new java.io.IOException("Image response exceeds configured size limit");
                }
                output.write(buffer, 0, read);
            }
        }
    }

    private static boolean isRemote(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }

    private static String extension(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path != null) {
                int dot = path.lastIndexOf('.');
                if (dot >= 0 && dot < path.length() - 1) {
                    String extension = path.substring(dot + 1).toLowerCase(Locale.ROOT);
                    if (ALLOWED_EXTENSIONS.contains(extension)) {
                        return extension;
                    }
                }
            }
        } catch (Exception ignored) {
            // 用默认后缀
        }
        return "jpg";
    }
}
