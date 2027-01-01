package com.blog.article.service.event;

import com.blog.article.domain.event.ArticleEmbeddingSyncEvent;
import com.blog.article.domain.event.ArticlePublishedEvent;
import com.blog.article.infrastructure.mapper.ArticleMapper;
import com.blog.article.infrastructure.vector.ArticleEmbeddingHandler;
import com.blog.common.event.FileAccessUrlRefreshedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 文章事件监听器
 *
 * <p>
 * 监听文章相关事件并执行副作用操作。
 * </p>
 *
 * <p>
 * 设计要点：
 * </p>
 * <ul>
 * <li>使用 @Async 异步执行，不阻塞主业务流程</li>
 * <li>每个副作用独立处理，互不影响</li>
 * <li>异常不会影响核心业务（事件发布成功即可）</li>
 * </ul>
 *
 * @author liusxml
 * @since 1.1.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ArticleEventListener {

    private final ArticleEmbeddingHandler embeddingHandler;
    private final ArticleMapper articleMapper;
    // 待实现: CacheManager, ArticleStatsService, NotificationService

    /**
     * 处理文件访问 URL 刷新事件：异步回写关联文章的封面图预签名 URL
     *
     * @param event 文件访问 URL 刷新完成事件
     */
    @Async
    @EventListener
    public void handleFileAccessUrlRefreshed(FileAccessUrlRefreshedEvent event) {
        if (event == null || event.fileId() == null || StringUtils.isBlank(event.accessUrl())) {
            return;
        }
        try {
            int updatedRows = articleMapper.updateCoverImageByFileId(event.fileId(), event.accessUrl());
            if (updatedRows > 0) {
                log.info("已同步更新文章封面预签名URL: fileId={}, updatedRows={}", event.fileId(), updatedRows);
            }
        } catch (Exception e) {
            log.error("同步更新文章封面预签名URL失败: fileId={}", event.fileId(), e);
        }
    }

    /**
     * 处理文章向量同步事件（在主事务提交后异步执行，彻底避免提交前脏读与回滚分叉）
     *
     * @param event 向量同步事件
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleArticleEmbeddingSync(ArticleEmbeddingSyncEvent event) {
        if (event == null || event.articleId() == null) {
            return;
        }
        if (event.removeOnly()) {
            embeddingHandler.removeSync(event.articleId());
        } else {
            embeddingHandler.generateAndSaveSync(event.articleId());
        }
    }

    /**
     * 处理文章发布事件
     *
     * <p>
     * 副作用列表：
     * </p>
     * <ol>
     * <li>清理相关缓存</li>
     * <li>初始化统计数据</li>
     * <li>异步生成文章向量</li>
     * <li>发送通知</li>
     * </ol>
     *
     * @param event 发布事件
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleArticlePublished(ArticlePublishedEvent event) {
        log.info("处理文章发布事件: articleId={}, title={}", event.getArticleId(), event.getTitle());

        try {
            // 1. 清理缓存
            clearCache(event);

            // 2. 初始化统计数据
            initializeStats(event);

            // 3. 生成向量（异步，不阻塞）
            generateEmbedding(event);

            // 4. 发送通知
            sendNotification(event);

            log.info("文章发布事件处理完成: articleId={}", event.getArticleId());
        } catch (Exception e) {
            // 异常不应影响核心业务
            log.error("文章发布事件处理失败: articleId={}", event.getArticleId(), e);
        }
    }

    /**
     * 清理缓存
     */
    private void clearCache(ArticlePublishedEvent event) {
        log.debug("清理文章缓存: articleId={}", event.getArticleId());
        // 待实现: 清除文章详情和列表缓存
    }

    /**
     * 初始化统计数据
     */
    private void initializeStats(ArticlePublishedEvent event) {
        log.debug("初始化文章统计: articleId={}", event.getArticleId());
        // 待实现: 初始化统计表记录
    }

    /**
     * 生成文章向量
     */
    private void generateEmbedding(ArticlePublishedEvent event) {
        log.debug("开始生成文章向量: articleId={}", event.getArticleId());
        embeddingHandler.generateAndSaveAsync(event.getArticleId());
    }

    /**
     * 发送通知
     */
    private void sendNotification(ArticlePublishedEvent event) {
        log.debug("发送文章发布通知: authorId={}", event.getAuthorId());
        // 待实现: 发送订阅通知
    }
}
