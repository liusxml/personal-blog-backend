package com.blog.article.domain.event;

/**
 * 文章向量同步事件
 * <p>
 * 配合 {@code @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)} 使用，
 * 确保主业务事务成功提交后再异步同步或清理 Qdrant 向量，避免提交前脏读及事务回滚导致的索引分叉。
 * </p>
 *
 * @param articleId  文章 ID
 * @param removeOnly true 表示仅清理向量（删除/归档），false 表示重新评估并同步向量
 * @author liusxml
 * @since 1.7.0
 */
public record ArticleEmbeddingSyncEvent(Long articleId, boolean removeOnly) {
}
