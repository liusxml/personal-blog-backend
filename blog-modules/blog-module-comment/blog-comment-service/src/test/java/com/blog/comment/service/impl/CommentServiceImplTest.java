package com.blog.comment.service.impl;

import com.blog.comment.api.enums.CommentStatus;
import com.blog.comment.domain.entity.CommentEntity;
import com.blog.comment.domain.entity.CommentLikeEntity;
import com.blog.comment.domain.event.CommentUnlikedEvent;
import com.blog.comment.domain.parser.MentionParser;
import com.blog.comment.domain.processor.CommentProcessorChain;
import com.blog.comment.domain.state.CommentState;
import com.blog.comment.domain.state.CommentStateFactory;
import com.blog.comment.infrastructure.converter.CommentConverter;
import com.blog.comment.infrastructure.mapper.CommentLikeMapper;
import com.blog.comment.infrastructure.mapper.CommentMapper;
import com.blog.comment.infrastructure.mapper.CommentReportMapper;
import com.blog.comment.metrics.CommentMetrics;
import com.blog.common.exception.BusinessException;
import com.blog.common.exception.SystemErrorCode;
import com.blog.common.utils.SecurityUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CommentServiceImpl 离线单元测试（越权防护 + 物理删除取消点赞 + 幂等点赞）
 *
 * @author liusxml
 * @since 1.8.0
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CommentServiceImpl 归属校验与点赞幂等测试")
class CommentServiceImplTest {

    @Mock
    private CommentMapper commentMapper;

    @Mock
    private CommentConverter converter;

    @Mock
    private CommentStateFactory stateFactory;

    @Mock
    private CommentProcessorChain processorChain;

    @Mock
    private CommentLikeMapper commentLikeMapper;

    @Mock
    private CommentReportMapper commentReportMapper;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private MentionParser mentionParser;

    @Mock
    private CommentMetrics commentMetrics;

    private CommentServiceImpl commentService;
    private MockedStatic<SecurityUtils> securityUtilsMock;

    @BeforeEach
    void setUp() {
        commentService = new CommentServiceImpl(
                converter,
                stateFactory,
                processorChain,
                commentLikeMapper,
                commentReportMapper,
                eventPublisher,
                mentionParser,
                new ObjectMapper(),
                commentMetrics);
        ReflectionTestUtils.setField(commentService, "baseMapper", commentMapper);
        securityUtilsMock = Mockito.mockStatic(SecurityUtils.class);
    }

    @AfterEach
    void tearDown() {
        if (securityUtilsMock != null) {
            securityUtilsMock.close();
        }
    }

    private void mockCurrentUser(Long userId, boolean isAdmin) {
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(userId);
        securityUtilsMock.when(() -> SecurityUtils.hasRole("ROLE_ADMIN")).thenReturn(isAdmin);
    }

    @Test
    @DisplayName("非评论作者且非管理员删除他人评论应抛出 ACCESS_DENIED")
    void deleteCommentByOtherUserShouldThrowAccessDenied() {
        mockCurrentUser(2L, false);
        CommentEntity comment = new CommentEntity();
        comment.setId(10L);
        comment.setCreateBy(1L);
        comment.setStatus(CommentStatus.APPROVED);
        when(commentMapper.selectById(10L)).thenReturn(comment);

        assertThatThrownBy(() -> commentService.deleteCommentByUser(10L))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(SystemErrorCode.ACCESS_DENIED);

        verifyNoInteractions(stateFactory);
    }

    @Test
    @DisplayName("评论作者本人删除自己的评论应成功执行状态流转")
    void deleteCommentByOwnerShouldSucceed() {
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        CommentEntity comment = new CommentEntity();
        comment.setId(10L);
        comment.setCreateBy(1L);
        comment.setStatus(CommentStatus.APPROVED);
        CommentState mockState = mock(CommentState.class);

        when(commentMapper.selectById(10L)).thenReturn(comment);
        when(stateFactory.getState(CommentStatus.APPROVED)).thenReturn(mockState);

        commentService.deleteCommentByUser(10L);

        verify(mockState).deleteByUser(comment);
        verify(commentMapper).updateById(comment);
    }

    @Test
    @DisplayName("管理员删除他人评论应放行")
    void deleteCommentByAdminShouldSucceed() {
        mockCurrentUser(99L, true);
        CommentEntity comment = new CommentEntity();
        comment.setId(10L);
        comment.setCreateBy(1L);
        comment.setStatus(CommentStatus.APPROVED);
        CommentState mockState = mock(CommentState.class);

        when(commentMapper.selectById(10L)).thenReturn(comment);
        when(stateFactory.getState(CommentStatus.APPROVED)).thenReturn(mockState);

        commentService.deleteCommentByUser(10L);

        verify(mockState).deleteByUser(comment);
        verify(commentMapper).updateById(comment);
    }

    @Test
    @DisplayName("非作者且非管理员修改他人评论应在 preUpdate 抛出 ACCESS_DENIED")
    void preUpdateByOtherUserShouldThrowAccessDenied() {
        mockCurrentUser(2L, false);
        CommentEntity existing = new CommentEntity();
        existing.setId(10L);
        existing.setCreateBy(1L);
        existing.setContent("原评论");

        CommentEntity updated = new CommentEntity();
        updated.setId(10L);
        updated.setContent("恶意篡改");

        when(commentMapper.selectById(10L)).thenReturn(existing);

        assertThatThrownBy(() -> commentService.preUpdate(updated))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(SystemErrorCode.ACCESS_DENIED);
    }

    @Test
    @DisplayName("取消点赞应执行物理删除并发布 CommentUnlikedEvent")
    void unlikeCommentShouldUsePhysicalDeleteAndPublishEvent() {
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(commentLikeMapper.hasLiked(1L, 20L)).thenReturn(true);
        when(commentLikeMapper.physicalDeleteByUserAndComment(1L, 20L)).thenReturn(1);

        commentService.unlikeComment(20L);

        verify(commentLikeMapper).physicalDeleteByUserAndComment(1L, 20L);
        verify(commentLikeMapper, never()).deleteById(any());
        verify(eventPublisher).publishEvent(any(CommentUnlikedEvent.class));
    }

    @Test
    @DisplayName("并发重复点赞触发 DuplicateKeyException 应按幂等忽略且不重复加计数")
    void likeCommentShouldHandleDuplicateKeyIdempotently() {
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(commentLikeMapper.hasLiked(1L, 20L)).thenReturn(false);
        when(commentLikeMapper.insert(any(CommentLikeEntity.class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry for uk_user_comment"));

        commentService.likeComment(20L);

        verifyNoInteractions(eventPublisher);
    }
}
