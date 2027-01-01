package com.blog.comment.infrastructure.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.blog.comment.domain.entity.CommentLikeEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 评论点赞 Mapper
 *
 * @author liusxml
 * @since 1.5.0
 */
@Mapper
public interface CommentLikeMapper extends BaseMapper<CommentLikeEntity> {

    /**
     * 查询用户是否已点赞（逻辑删除自动过滤 is_deleted=1）
     *
     * @param userId    用户ID
     * @param commentId 评论ID
     * @return 是否已点赞
     */
    default boolean hasLiked(Long userId, Long commentId) {
        return exists(new LambdaQueryWrapper<CommentLikeEntity>()
                .eq(CommentLikeEntity::getUserId, userId)
                .eq(CommentLikeEntity::getCommentId, commentId));
    }

    /**
     * 物理删除用户对指定评论的点赞记录（含历史上逻辑删除残留）
     * <p>
     * cmt_comment_like 存在 uk_user_comment (user_id, comment_id) 唯一索引，
     * 使用 @TableLogic 逻辑删除会导致二次点赞触发 DuplicateKeyException；
     * 自定义 @Delete SQL 不受 MyBatis-Plus 逻辑删除拦截器改写。
     * </p>
     *
     * @param userId    用户ID
     * @param commentId 评论ID
     * @return 实际删除行数
     */
    @Delete("DELETE FROM cmt_comment_like WHERE user_id = #{userId} AND comment_id = #{commentId}")
    int physicalDeleteByUserAndComment(@Param("userId") Long userId, @Param("commentId") Long commentId);
}
