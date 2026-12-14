package com.xiangli.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 上传目录配置，对应 {@code xiangli.upload-dir}。
 * <p>
 * 单独抽出来是为了让「上传目录」只有一个读取入口：
 * 之前 {@code UploadController} 和 {@code ShopImageDownloader} 各自用
 * {@code @Value("${xiangli.upload-dir:./imgs/}")} 读一次，路径规则分散在两处，
 * 改一次要改两遍。
 * <p>
 * 默认值仍是原来的本机绝对路径，保证现有本地环境不做任何配置也能跑；
 * 生产必须用环境变量 {@code XIANGLI_UPLOAD_DIR} 覆盖（见 docs/ops-checklist.md）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "xiangli")
public class UploadProperties {

    /** 图片上传目录（指向 nginx 静态资源目录） */
    private String uploadDir = "./imgs/";

    /** 上传盘保留的最小可用空间，避免图片挤占应用和日志空间。 */
    private long uploadReserveBytes = 512L * 1024 * 1024;
}
