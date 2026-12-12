package com.xiangli;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.scheduling.annotation.EnableScheduling;

@MapperScan({
        "com.xiangli.modules.user.mapper",
        "com.xiangli.modules.shop.mapper",
        "com.xiangli.modules.content.mapper",
        "com.xiangli.modules.social.mapper",
        "com.xiangli.modules.order.mapper",
        "com.xiangli.infrastructure.task.mapper"
})
@SpringBootApplication
@EnableAspectJAutoProxy(exposeProxy = true)
@EnableScheduling
public class XiangliApplication {

    public static void main(String[] args) {
        SpringApplication.run(XiangliApplication.class, args);
    }

}
