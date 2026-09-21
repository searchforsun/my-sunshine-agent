package com.sunshine.skill.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import jakarta.annotation.PostConstruct;

@Getter
@Setter
@ConfigurationProperties(prefix = "skill")
public class SkillStorageProperties {

    private Storage storage = new Storage();

    @Getter
    @Setter
    public static class Storage {
        /** local | minio */
        private String type = "minio";
        private String baseDir = "data/skills";
        private Minio minio = new Minio();
    }

    @Getter
    @Setter
    public static class Minio {
        private String endpoint = "http://ecs4c16g:9000";
        /** 凭据默认空：Nacos 侧经 ${MINIO_ACCESS_KEY}/${MINIO_SECRET_KEY} env 注入，缺失时启动 fail-fast */
        private String accessKey = "";
        private String secretKey = "";
        private String bucket = "sunshine-skills";
    }

    public String getBaseDir() {
        return storage.getBaseDir();
    }

    public boolean isMinio() {
        return "minio".equalsIgnoreCase(storage.getType());
    }

    /** minio 存储时凭据必须就位（经 MINIO_ACCESS_KEY/MINIO_SECRET_KEY env 注入） */
    @PostConstruct
    void requireCredentials() {
        if (isMinio() && (storage.getMinio().getAccessKey().isBlank()
                || storage.getMinio().getSecretKey().isBlank())) {
            throw new IllegalStateException("skill.storage.minio access-key/secret-key 未配置（经 MINIO_ACCESS_KEY/MINIO_SECRET_KEY 注入）");
        }
    }
}
