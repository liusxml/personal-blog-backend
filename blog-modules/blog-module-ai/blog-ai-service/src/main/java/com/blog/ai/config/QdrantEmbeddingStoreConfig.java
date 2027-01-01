package com.blog.ai.config;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 自建 Qdrant 向量数据库配置
 *
 * <p>
 * 提供两个 Spring Bean：
 * </p>
 * <ul>
 *   <li>{@link EmbeddingStore} — 供 {@code ArticleEmbeddingHandler}（写入）
 *       和 {@code RagServiceImpl}（检索）使用</li>
 *   <li>{@link QdrantClient} — 供 {@code QdrantCollectionInitializer} 管理 Collection 生命周期</li>
 * </ul>
 *
 * <p>
 * 连接说明：生产环境通过 Docker 内网 {@code qdrant:6334} 非 TLS gRPC 连接自建 Qdrant 容器；
 * 本地开发默认连接 {@code 127.0.0.1:6334}（可通过 SSH 隧道转发至 VPS）。
 * API Key 通过环境变量 {@code QDRANT_API_KEY} 注入，禁止硬编码。
 * </p>
 *
 * @author liusxml
 * @since 1.3.0
 */
@Slf4j
@Configuration
public class QdrantEmbeddingStoreConfig {

    @Value("${qdrant.host:127.0.0.1}")
    private String host;

    @Value("${qdrant.port:6334}")
    private int port;

    @Value("${qdrant.use-tls:false}")
    private boolean useTls;

    @Value("${qdrant.api-key:}")
    private String apiKey;

    @Value("${qdrant.collection-name:articles}")
    private String collectionName;

    /**
     * Qdrant gRPC 客户端 Bean（全局复用单条 gRPC Channel）
     *
     * <p>
     * 使用官方 {@code QdrantGrpcClient.newBuilder(host, port, useTls, checkCompatibility)} 重载：
     * <ul>
     *   <li>{@code useTransportLayerSecurity}：默认 {@code false}，适配 Docker 内网与 SSH 隧道直连自建实例</li>
     *   <li>{@code checkCompatibility = false}：跳过启动时的版本比对探针，避免客户端与服务端小版本差异产生噪音警告</li>
     * </ul>
     * </p>
     */
    @Bean
    public QdrantClient qdrantClient() {
        var builder = QdrantGrpcClient.newBuilder(host, port, useTls, false);
        if (StringUtils.isNotBlank(apiKey)) {
            builder.withApiKey(apiKey);
        }
        return new QdrantClient(builder.build());
    }

    /**
     * Qdrant EmbeddingStore Bean
     *
     * <p>
     * 直接复用上方的 {@link QdrantClient} Bean，避免重复建立第二条底层 Netty gRPC 连接池。
     * </p>
     */
    @Bean
    public EmbeddingStore<TextSegment> embeddingStore(QdrantClient qdrantClient) {
        log.info("Initializing QdrantEmbeddingStore: host={}, port={}, useTls={}, collection={}",
                host, port, useTls, collectionName);
        return QdrantEmbeddingStore.builder()
                .client(qdrantClient)
                .collectionName(collectionName)
                .build();
    }
}
