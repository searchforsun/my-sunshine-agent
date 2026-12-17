package com.sunshine.chatimage.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import jakarta.annotation.PostConstruct;

/** 聊天图片 MinIO 存储配置 */
@Data
@ConfigurationProperties(prefix = "chat-image")
public class ChatImageProperties {
    private Minio minio = new Minio();
    /** 允许的图片扩展名（小写，含点） */
    private String allowedExtensions = ".png,.jpg,.jpeg,.webp,.gif";
    /** 单张上限（字节） */
    private long maxBytes = 10 * 1024 * 1024;

    @Data
    public static class Minio {
        private String endpoint = "http://ecs4c16g:9000";
        /** 凭据默认空：Nacos 侧经 ${MINIO_ACCESS_KEY}/${MINIO_SECRET_KEY} env 注入，缺失时启动 fail-fast */
        private String accessKey = "";
        private String secretKey = "";
        private String bucket = "sunshine-chat-images";
        /** 对外可访问基址（模型/浏览器拉取），缺省同 endpoint */
        private String publicEndpoint = "";
    }

    @PostConstruct
    void requireCredentials() {
        if (minio.getAccessKey().isBlank() || minio.getSecretKey().isBlank()) {
            throw new IllegalStateException("chat-image.minio access-key/secret-key 未配置（经 MINIO_ACCESS_KEY/MINIO_SECRET_KEY 注入）");
        }
    }
}
