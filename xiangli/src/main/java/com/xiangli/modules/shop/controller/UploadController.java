package com.xiangli.modules.shop.controller;

import com.xiangli.modules.content.entity.Blog;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.xiangli.common.result.Result;
import lombok.extern.slf4j.Slf4j;
import com.xiangli.config.UploadProperties;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/**
 * 图片上传。
 * <p>
 * 上传目录由 {@code xiangli.upload-dir} 指定，指向 nginx 的静态资源目录，
 * 这样上传完的文件可以直接通过 {@code http://localhost:8080/imgs/...} 访问。
 */
@Slf4j
@RestController
@RequestMapping("upload")
public class UploadController {

    @Resource
    private UploadProperties uploadProperties;

    /** 统一从配置读上传目录，避免路径规则散落在多个类里 */
    private String uploadDir() {
        return uploadProperties.getUploadDir();
    }

    @PostMapping("blog")
    public Result uploadImage(@RequestParam("file") MultipartFile image) {
        try {
            String originalFilename = image.getOriginalFilename();
            String fileName = createNewFileName(originalFilename);
            image.transferTo(new File(uploadDir(), fileName));
            log.debug("文件上传成功，{}", fileName);
            return Result.ok(fileName);
        } catch (IOException e) {
            throw new RuntimeException("文件上传失败", e);
        }
    }

    @GetMapping("/blog/delete")
    public Result deleteBlogImg(@RequestParam("name") String filename) {
        File file = new File(uploadDir(), filename);
        if (file.isDirectory()) {
            return Result.fail("错误的文件名称");
        }
        FileUtil.del(file);
        return Result.ok();
    }

    private String createNewFileName(String originalFilename) {
        // 获取后缀
        String suffix = StrUtil.subAfter(originalFilename, ".", true);
        // 生成文件名
        String name = UUID.randomUUID().toString();
        int hash = name.hashCode();
        int d1 = hash & 0xF;
        int d2 = (hash >> 4) & 0xF;
        // 按哈希分两级目录，避免单目录文件过多
        File dir = new File(uploadDir(), StrUtil.format("/blogs/{}/{}", d1, d2));
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return StrUtil.format("/blogs/{}/{}/{}.{}", d1, d2, name, suffix);
    }
}
