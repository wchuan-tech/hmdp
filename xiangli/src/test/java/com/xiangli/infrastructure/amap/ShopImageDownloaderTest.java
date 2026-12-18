package com.xiangli.infrastructure.amap;

import com.sun.net.httpserver.HttpServer;
import com.xiangli.config.UploadProperties;
import com.xiangli.modules.shop.entity.Shop;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShopImageDownloaderTest {
    @TempDir
    Path temp;

    @Test
    void oversizedResponseIsStoppedBeforeItCanConsumeUnboundedDisk() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oversized.jpg", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[64 * 1024];
            try (var output = exchange.getResponseBody()) {
                for (int i = 0; i < 160; i++) output.write(chunk);
            } catch (java.io.IOException ignored) {
                // The downloader is expected to close the response once the configured limit is crossed.
            }
        });
        server.start();
        try {
            UploadProperties properties = new UploadProperties();
            properties.setUploadDir(temp.toString());
            ShopImageDownloader downloader = new ShopImageDownloader();
            ReflectionTestUtils.setField(downloader, "uploadProperties", properties);
            Shop shop = new Shop();
            shop.setImages("http://127.0.0.1:" + server.getAddress().getPort() + "/oversized.jpg");

            int downloaded = downloader.download(java.util.List.of(shop));

            assertEquals(0, downloaded);
            assertTrue(shop.getImages().contains("/oversized.jpg"));
            Path shopImages = temp.resolve("shops");
            try (var files = Files.list(shopImages)) {
                assertEquals(0, files.count());
            }
        } finally {
            server.stop(0);
        }
    }
}
