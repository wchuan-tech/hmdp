package com.xiangli.modules.shop.controller;

import com.xiangli.common.context.UserHolder;
import com.xiangli.config.UploadProperties;
import com.xiangli.modules.user.dto.UserDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class UploadControllerTest {
    @TempDir Path root;
    private UploadController controller;

    @BeforeEach
    void setup() {
        UploadProperties properties = new UploadProperties();
        properties.setUploadDir(root.toString());
        controller = new UploadController(properties);
        login(7L);
    }

    private void login(long id) {
        UserDTO user = new UserDTO();
        user.setId(id);
        UserHolder.saveUser(user);
    }

    @AfterEach
    void clear() {
        UserHolder.removeUser();
    }

    private byte[] image(String format, int width) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, 2, BufferedImage.TYPE_INT_RGB), format, out);
        out.write("extra-data".getBytes());
        return out.toByteArray();
    }

    @Test
    void reencodesAndAllowsOnlyOwnerToDelete() throws Exception {
        for (String format : new String[]{"png", "jpeg"}) {
            var file = new MockMultipartFile("file", "test." + format, "image/" + format, image(format, 3));
            var result = controller.uploadImage(file);
            assertTrue(result.getSuccess());
            String name = result.getData().toString();
            assertTrue(name.startsWith("/blogs/u7/"));
            Path target = root.resolve(name.substring(1));
            assertEquals(3, ImageIO.read(target.toFile()).getWidth());
            assertTrue(Files.size(target) < file.getSize());
            login(8L);
            assertFalse(controller.deleteBlogImg(name).getSuccess());
            assertTrue(Files.exists(target));
            login(7L);
            assertTrue(controller.deleteBlogImg(name).getSuccess());
            assertFalse(Files.exists(target));
        }
    }

    @Test
    void respectsFreeSpaceReserve() throws Exception {
        UploadProperties properties = new UploadProperties();
        properties.setUploadDir(root.toString());
        properties.setUploadReserveBytes(Long.MAX_VALUE);
        var file = new MockMultipartFile("file", "test.png", "image/png", image("png", 3));
        assertFalse(new UploadController(properties).uploadImage(file).getSuccess());
    }

    @Test
    void rejectsNonCanonicalNamesAndLeavesOtherFilesAlone() throws Exception {
        Path sentinel = Files.writeString(root.resolve("keep.txt"), "safe");
        for (String name : new String[]{"keep.txt", "/blogs/u7/../keep.txt", "/blogs/u7/", sentinel.toString()}) {
            assertFalse(controller.deleteBlogImg(name).getSuccess());
        }
        assertEquals("safe", Files.readString(sentinel));
    }

    @Test
    void rejectsUnsupportedMismatchedAndOversizedImages() throws Exception {
        byte[] png = image("png", 3);
        for (MockMultipartFile file : new MockMultipartFile[]{
                new MockMultipartFile("file", "image.svg", "image/svg+xml", png),
                new MockMultipartFile("file", "image.png", "image/png", "not an image".getBytes()),
                new MockMultipartFile("file", "image.jpg", "image/jpeg", png),
                new MockMultipartFile("file", "image.png", "image/png", image("png", 8193)),
                new MockMultipartFile("file", "image.png", "image/png", new byte[5 * 1024 * 1024 + 1])}) {
            assertFalse(controller.uploadImage(file).getSuccess());
        }
        assertFalse(Files.exists(root.resolve("blogs")));
    }
}
