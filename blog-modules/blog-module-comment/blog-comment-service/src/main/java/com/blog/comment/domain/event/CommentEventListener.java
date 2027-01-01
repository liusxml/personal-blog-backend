package com.blog.comment.domain.event;

import com.blog.comment.infrastructure.mapper.CommentMapper;
import com.blog.system.api.service.INotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 评论事件监听器
 * <p>
 * 统一采用 {@code @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)}，
 * 确保评论、点赞、举报主事务成功提交后再异步执行计数与通知，杜绝事务回滚后的计数漂移与幽灵通知。
 * </p>
 *
 * @author liusxml
 * @since 1.5.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CommentEventListener {

    private final CommentMapper commentMapper;
    private final INotificationService notificationService;

    /**
     * 处理点赞事件（事务提交后异步，Spring 6.2 要求 @TransactionalEventListener 搭配显式 REQUIRES_NEW）
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void handleCommentLiked(CommentLikedEvent event) {
        log.info("处理点赞事件: commentId={}", event.getCommentId());

        // 更新点赞数 +1
        commentMapper.incrementLikeCount(event.getCommentId());
    }

    /**
     * 处理取消点赞事件（事务提交后异步，Spring 6.2 要求 @TransactionalEventListener 搭配显式 REQUIRES_NEW）
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void handleCommentUnliked(CommentUnlikedEvent event) {
        log.info("处理取消点赞事件: commentId={}", event.getCommentId());

        // 更新点赞数 -1
        commentMapper.decrementLikeCount(event.getCommentId());
    }

    /**
     * 处理举报事件（事务提交后异步）
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleCommentReported(CommentReportedEvent event) {
        log.warn("评论被举报: commentId={}, reportId={}",
                event.getCommentId(), event.getReportId());

        // TODO: Phase 7 - 发送通知给管理员
    }

    /**
     * 处理@提及事件（事务提交后异步）
     * <p>
     * Phase 7: 集成通知服务，为被提及的用户创建通知
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleUserMentioned(UserMentionedEvent event) {
        log.info("处理@提及事件: commentId={}, 提及用户数={}, mentionerId={}",
                event.getCommentId(),
                event.getMentionedUserIds().size(),
                event.getMentionerId());

        // ✅ Phase 7: 创建@提及通知
        notificationService.createMentionNotifications(
                event.getCommentId(),
                event.getMentionedUserIds(),
                event.getMentionerId());
    }

    /**
     * 处理评论回复事件（事务提交后异步）
     * <p>
     * Phase 7: 集成通知服务，为被回复用户创建通知
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleCommentReplied(CommentRepliedEvent event) {
        log.info("处理回复事件: commentId={}, parentId={}, repliedUserId={}, replierId={}",
                event.getCommentId(),
                event.getParentCommentId(),
                event.getRepliedUserId(),
                event.getReplierId());

        // ✅ Phase 7: 创建回复通知
        notificationService.createReplyNotification(
                event.getCommentId(),
                event.getRepliedUserId(),
                event.getReplierId());
    }
}
