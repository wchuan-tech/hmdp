package com.xiangli.modules.ai.multimodal;

import com.xiangli.config.UploadProperties;
import com.xiangli.modules.user.dto.UserDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiImageAttachmentServiceTest {
    @TempDir Path temp;

    @Test
    void resolvesOnlyCurrentUsersBoundedUploads() throws Exception {
        UploadProperties properties = new UploadProperties();
        properties.setUploadDir(temp.toString());
        Path dir = Files.createDirectories(temp.resolve("blogs/u42"));
        String name = "11111111-1111-1111-1111-111111111111.jpg";
        Files.write(dir.resolve(name), new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff});
        UserDTO user = new UserDTO();
        user.setId(42L);

        var media = new AiImageAttachmentService(properties).resolve(List.of("/blogs/u42/" + name), user);

        assertEquals(1, media.size());
        assertEquals("image/jpeg", media.getFirst().getMimeType().toString());
        assertArrayEquals(new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff}, media.getFirst().getDataAsByteArray());
    }

    @Test
    void rejectsAnonymousForeignAndTraversalReferences() throws Exception {
        UploadProperties properties = new UploadProperties();
        properties.setUploadDir(temp.toString());
        Files.createDirectories(temp.resolve("blogs/u42"));
        AiImageAttachmentService service = new AiImageAttachmentService(properties);
        UserDTO user = new UserDTO();
        user.setId(42L);

        assertThrows(IllegalArgumentException.class, () -> service.resolve(
                List.of("/blogs/u42/11111111-1111-1111-1111-111111111111.jpg"), null));
        assertThrows(IllegalArgumentException.class, () -> service.resolve(
                List.of("/blogs/u7/11111111-1111-1111-1111-111111111111.jpg"), user));
        assertThrows(IllegalArgumentException.class, () -> service.resolve(
                List.of("/blogs/u42/../secret.jpg"), user));
        assertThrows(IllegalArgumentException.class, () -> service.resolve(List.of("a", "b", "c", "d"), user));
    }
}
