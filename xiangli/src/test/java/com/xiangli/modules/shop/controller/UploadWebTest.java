package com.xiangli.modules.shop.controller;

import com.xiangli.infrastructure.mq.VoucherOrderConsumer;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UploadWebTest {
    @MockitoBean private VoucherOrderConsumer voucherOrderConsumer;
    @Resource private MockMvc mvc;

    @Test
    void requiresLoginAndDoesNotMapDeleteToGet() throws Exception {
        mvc.perform(multipart("/upload/blog").file("file", new byte[]{1}))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/upload/blog/delete").param("name", "missing"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/upload/blog/delete").param("name", "missing"))
                .andExpect(status().isMethodNotAllowed());
    }
}
