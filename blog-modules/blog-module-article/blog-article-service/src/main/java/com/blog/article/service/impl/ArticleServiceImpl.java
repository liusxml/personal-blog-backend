package com.blog.article.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.blog.ai.api.service.TextEmbeddingService;
import com.blog.article.api.dto.ArticleDTO;
import com.blog.article.api.dto.ArticleQueryDTO;
import com.blog.article.api.enums.ArticleStatus;
import com.blog.article.api.vo.ArticleDetailVO;
import com.blog.article.api.vo.ArticleListVO;
import com.blog.article.domain.entity.ArticleEntity;
import com.blog.article.domain.event.ArticleEmbeddingSyncEvent;
import com.blog.article.domain.event.ArticlePublishedEvent;
import com.blog.article.domain.state.ArticleState;
import com.blog.article.domain.state.ArticleStateFactory;
import com.blog.article.infrastructure.converter.ArticleConverter;
import com.blog.article.infrastructure.mapper.ArticleMapper;
import com.blog.article.metrics.ArticleMetrics;
import com.blog.article.service.IArticleService;
import com.blog.article.service.ITagService;
import com.blog.article.service.chain.ContentProcessor;
import com.blog.article.service.chain.ProcessResult;
import com.blog.article.vo.TagVO;
import com.blog.common.base.BaseServiceImpl;
import com.blog.common.event.FileAccessUrlRefreshRequestEvent;
import com.blog.common.exception.BusinessException;
import com.blog.common.exception.SystemErrorCode;
import com.blog.common.model.PageResult;
import com.blog.common.utils.PresignedUrlUtils;
import com.blog.common.utils.SecurityUtils;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.Serializable;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 文章服务实现
 *
 * <p>
 * 遵循项目规范：
 * </p>
 * <ul>
 * <li>继承 BaseServiceImpl 获得 CRUD 能力</li>
 * <li>使用构造注入（显式调用 super）</li>
 * <li>抛出 BusinessException 处理异常</li>
 * <li>使用 @Slf4j 记录日志</li>
 * </ul>
 *
 * <p>
 * 核心功能：
 * </p>
 * <ul>
 * <li>文章发布/归档/恢复（状态流转）</li>
 * <li>相关文章推荐（向量搜索）</li>
 * <li>浏览量统计（异步更新）</li>
 * <li>访问权限校验</li>
 * </ul>
 *
 * @author liusxml
 * @since 1.0.0
 */
@Slf4j
@Service
public class ArticleServiceImpl
        extends BaseServiceImpl<ArticleMapper, ArticleEntity, ArticleDetailVO, ArticleDTO, ArticleConverter>
        implements IArticleService {

    private final ArticleConverter converter;
    private final ArticleStateFactory stateFactory;
    private final ContentProcessor contentProcessorChain;
    private final ApplicationEventPublisher eventPublisher;
    private final ArticleMapper articleMapper;
    private final ArticleMetrics articleMetrics;
    private final BingWallpaperService bingWallpaperService;
    private final ITagService tagService;
    /**
     * Qdrant 相关文章语义搜索（Rule 5.3：构造注入）
     */
    private final TextEmbeddingService embeddingService;
    private final EmbeddingStore<TextSegment> embeddingStore;

    /**
     * 调用父类构造函数注入 converter
     */
    public ArticleServiceImpl(ArticleConverter converter,
                              ArticleStateFactory stateFactory,
                              ContentProcessor contentProcessorChain,
                              ApplicationEventPublisher eventPublisher,
                              ArticleMapper articleMapper,
                              ArticleMetrics articleMetrics,
                              BingWallpaperService bingWallpaperService,
                              ITagService tagService,
                              TextEmbeddingService embeddingService,
                              EmbeddingStore<TextSegment> embeddingStore) {
        super(converter);
        this.converter = converter;
        this.stateFactory = stateFactory;
        this.contentProcessorChain = contentProcessorChain;
        this.eventPublisher = eventPublisher;
        this.articleMapper = articleMapper;
        this.articleMetrics = articleMetrics;
        this.bingWallpaperService = bingWallpaperService;
        this.tagService = tagService;
        this.embeddingService = embeddingService;
        this.embeddingStore = embeddingStore;
    }

    /**
     * 保存前钩子：设置默认值 + 内容处理
     *
     * <p>
     * 使用责任链模式处理内容：
     * </p>
     * <ol>
     * <li>XSS过滤</li>
     * <li>Markdown转HTML</li>
     * <li>生成目录</li>
     * <li>提取摘要</li>
     * </ol>
     *
     * @param entity 实体
     */
    @Override
    protected void preSave(ArticleEntity entity) {
        log.info("创建文章: title={}", entity.getTitle());

        // 如果没有封面图，从近7天壁纸中随机选择一张
        if (StringUtils.isBlank(entity.getCoverImage())) {
            String bingWallpaper = bingWallpaperService.getRandomWallpaper();
            if (StringUtils.isNotBlank(bingWallpaper)) {
                entity.setCoverImage(bingWallpaper);
                log.info("文章无封面图，已自动填充必应壁纸: {}", bingWallpaper);
            }
        }

        // 设置默认状态为草稿
        if (entity.getStatus() == null) {
            entity.setStatus(ArticleStatus.DRAFT.getCode());
        }

        // 设置作者ID为当前登录用户（必填字段）
        if (entity.getAuthorId() == null) {
            Long currentUserId = SecurityUtils.getCurrentUserId();
            if (currentUserId != null) {
                entity.setAuthorId(currentUserId);
                log.debug("自动设置作者ID: authorId={}", currentUserId);
            } else {
                log.error("创建文章失败: 无法获取当前登录用户");
                throw new BusinessException(SystemErrorCode.UNAUTHORIZED);
            }
        }

        // 设置默认特性标记（使用 Objects.requireNonNullElse 替代 if-null 检查）
        entity.setIsTop(Objects.requireNonNullElse(entity.getIsTop(), 0));
        entity.setIsFeatured(Objects.requireNonNullElse(entity.getIsFeatured(), 0));
        entity.setIsCommentDisabled(Objects.requireNonNullElse(entity.getIsCommentDisabled(), 0));

        // 使用责任链处理内容
        if (StringUtils.isNotBlank(entity.getContent())) {
            ProcessResult result = new ProcessResult();
            result.setMarkdown(entity.getContent());

            // 通过处理链
            result = contentProcessorChain.process(result);

            if (result.isSuccess()) {
                entity.setContentHtml(result.getHtml());
                entity.setTocJson(result.getTocJson());

                // 如果没有手动填写摘要，使用自动提取的
                if (StringUtils.isBlank(entity.getSummary())) {
                    entity.setSummary(result.getSummary());
                }

                log.debug("内容处理完成: HTML长度={}, TOC长度={}, 摘要长度={}",
                        result.getHtml().length(),
                        result.getTocJson().length(),
                        result.getSummary().length());
            } else {
                log.error("内容处理失败: {}", result.getErrorMessage());
            }
        }
    }

    /**
     * 更新前钩子
     *
     * @param entity 实体
     */
    @Override
    protected void preUpdate(ArticleEntity entity) {
        log.info("更新文章: id={}, title={}", entity.getId(), entity.getTitle());
    }

    /**
     * 重写保存方法：文章主体落库后，同步持久化文章与标签的关联关系
     *
     * @param dto 文章创建 DTO
     * @return 新创建的文章主键 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Serializable saveByDto(ArticleDTO dto) {
        Serializable id = super.saveByDto(dto);
        if (id != null && CollectionUtils.isNotEmpty(dto.getTagIds())) {
            Long articleId = Long.parseLong(id.toString());
            tagService.bindArticleTags(articleId, dto.getTagIds());
        }
        return id;
    }

    /**
     * 重写更新方法：保存成功后同步更新标签关联并异步刷新 embedding
     *
     * <p>
     * 不在 {@code preUpdate} 中触发，因为 preUpdate 在 DB 保存之前执行，
     * 而 {@code generateAndSaveAsync} 是 @Async 异步从 DB 重新加载文章，
     * 可能读到旧数据。在 super.updateByDto() 完成后触发才安全。
     * </p>
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean updateByDto(ArticleDTO dto) {
        boolean success = super.updateByDto(dto);
        if (success && dto.getId() != null) {
            Long articleId = Long.parseLong(dto.getId().toString());
            // 若 DTO 中显式传入了 tagIds（含空列表表示清空标签），同步覆盖更新文章标签关联
            if (dto.getTagIds() != null) {
                tagService.bindArticleTags(articleId, dto.getTagIds());
            }
            // 通过事务提交后事件异步刷新向量（Qdrant + MySQL 双写），避免未提交脏读与回滚分叉
            eventPublisher.publishEvent(new ArticleEmbeddingSyncEvent(articleId, false));
        }
        return success;
    }

    /**
     * 重写删除方法：逻辑删除成功后清理标签关联并异步清理 Qdrant 向量
     *
     * <p>
     * 防止已删除文章的向量作为"幽灵数据"留在 Qdrant 中，
     * 影响相关文章推荐和 RAG 问答结果。
     * </p>
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean removeById(Serializable id) {
        boolean success = super.removeById(id);
        if (success && id != null) {
            Long articleId = Long.parseLong(id.toString());
            tagService.bindArticleTags(articleId, Collections.emptyList());
            eventPublisher.publishEvent(new ArticleEmbeddingSyncEvent(articleId, true));
        }
        return success;
    }

    /**
     * 重写按 ID 查询详情 VO 方法：回填文章关联的标签列表
     *
     * @param id 文章主键 ID
     * @return 填充了标签信息的文章详情 VO
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<ArticleDetailVO> getVoById(Serializable id) {
        Optional<ArticleDetailVO> voOpt = super.getVoById(id);
        if (voOpt.isPresent() && id != null) {
            ArticleDetailVO detailVo = voOpt.get();
            detailVo.setCoverImage(resolveFreshCoverImage(detailVo.getCoverImageId(), detailVo.getCoverImage()));
            Long articleId = Long.parseLong(id.toString());
            List<TagVO> tags = tagService.listTagsByArticleId(articleId);
            List<ArticleDetailVO.TagVO> detailTags = tags.stream().map(tag -> {
                ArticleDetailVO.TagVO item = new ArticleDetailVO.TagVO();
                item.setId(tag.getId());
                item.setName(tag.getName());
                item.setSlug(tag.getSlug());
                item.setColor(tag.getColor());
                return item;
            }).toList();
            detailVo.setTags(detailTags);
        }
        return voOpt;
    }

    /**
     * 发布文章
     *
     * <p>
     * 使用状态模式处理状态流转，避免 if-else。
     * </p>
     *
     * <p>
     * 副作用：
     * </p>
     * <ul>
     * <li>设置发布时间</li>
     * <li>触发 ArticlePublishedEvent (TODO)</li>
     * <li>初始化统计数据（由监听器处理）</li>
     * <li>生成向量（由监听器异步处理）</li>
     * </ul>
     *
     * @param articleId 文章ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void publishArticle(Long articleId) {
        log.info("发布文章: articleId={}", articleId);

        ArticleEntity article = baseMapper.selectById(articleId);
        if (article == null) {
            throw new IllegalArgumentException("文章不存在");
        }

        // 使用状态模式处理发布逻辑
        ArticleState state = stateFactory.getState(article);
        state.publish(article);

        // 更新数据库
        baseMapper.updateById(article);

        // 发布 ArticlePublishedEvent（异步处理副作用）
        ArticlePublishedEvent event = new ArticlePublishedEvent(
                this,
                article.getId(),
                article.getAuthorId(),
                article.getTitle());
        eventPublisher.publishEvent(event);

        // 记录 Micrometer 指标
        articleMetrics.recordPublish();

        log.info("文章发布成功: id={}, 事件已发布", articleId);
    }

    /**
     * 归档文章
     *
     * <p>
     * 使用状态模式处理状态流转。
     * </p>
     *
     * @param articleId 文章ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void archiveArticle(Long articleId) {
        log.info("归档文章: articleId={}", articleId);

        ArticleEntity article = baseMapper.selectById(articleId);
        if (article == null) {
            throw new IllegalArgumentException("文章不存在");
        }

        // 使用状态模式处理归档逻辑
        ArticleState state = stateFactory.getState(article);
        state.archive(article);

        baseMapper.updateById(article);

        // 归档后在事务提交后清理 Qdrant 向量
        eventPublisher.publishEvent(new ArticleEmbeddingSyncEvent(articleId, true));

        log.info("文章归档成功: id={}", articleId);
    }

    /**
     * 恢复归档文章
     *
     * <p>
     * 使用状态模式处理状态流转。
     * </p>
     *
     * @param articleId 文章ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void unarchiveArticle(Long articleId) {
        log.info("恢复归档文章: articleId={}", articleId);

        ArticleEntity article = baseMapper.selectById(articleId);
        if (article == null) {
            throw new IllegalArgumentException("文章不存在");
        }

        // 使用状态模式处理恢复逻辑
        ArticleState state = stateFactory.getState(article);
        state.unarchive(article);

        baseMapper.updateById(article);

        // 恢复后在事务提交后按可见性条件重新同步向量
        eventPublisher.publishEvent(new ArticleEmbeddingSyncEvent(articleId, false));

        log.info("文章恢复成功: id={}", articleId);
    }

    /**
     * 获取相关文章推荐（基于向量搜索）
     *
     * <p>
     * 使用MySQL 9.4 VECTOR相似度搜索。
     * </p>
     *
     * <p>
     * 降级策略：
     * </p>
     * <ul>
     * <li>如果文章没有向量，返回同分类文章</li>
     * <li>如果查询失败，返回最新文章</li>
     * </ul>
     *
     * @param articleId 文章ID
     * @param limit     返回数量
     * @return 相关文章列表
     */
    @Override
    public List<ArticleListVO> getRelatedArticles(Long articleId, Integer limit) {
        log.debug("获取相关文章: articleId={}, limit={}", articleId, limit);

        try {
            ArticleEntity article = articleMapper.selectById(articleId);
            if (article == null) {
                return List.of();
            }

            // Qdrant 语义相似度搜索（标题不为空时尝试，避免空文本 embed）
            if (StringUtils.isNotBlank(article.getTitle())) {
                try {
                    String text = buildEmbeddingText(article);
                    float[] vector = embeddingService.embed(text);
                    // EmbeddingSearchRequest.filter() 在 Qdrant 服务端排除自身，比代码层过滤更高效
                    EmbeddingSearchRequest req = EmbeddingSearchRequest.builder()
                            .queryEmbedding(Embedding.from(vector))
                            .maxResults(limit)
                            .minScore(0.5)
                            .filter(MetadataFilterBuilder.metadataKey("articleId")
                                    .isNotEqualTo(articleId.toString()))
                            .build();
                    List<EmbeddingMatch<TextSegment>> matches = embeddingStore.search(req).matches();
                    if (!matches.isEmpty()) {
                        List<Long> ids = matches.stream()
                                .map(m -> Long.parseLong(m.embedded().metadata().getString("articleId")))
                                .collect(Collectors.toList());
                        // 用 LambdaQueryWrapper in()，替代 deprecated 的 selectBatchIds
                        List<ArticleEntity> related = articleMapper.selectList(
                                new LambdaQueryWrapper<ArticleEntity>().in(ArticleEntity::getId, ids));
                        if (!related.isEmpty()) {
                            return related.stream().map(this::mapListVoWithFreshCover).toList();
                        }
                    }
                } catch (Exception e) {
                    log.warn("Qdrant search failed, fallback to category: articleId={}, reason={}",
                            articleId, e.getMessage());
                }
            }

            // 降级策略：同分类
            if (article.getCategoryId() != null) {
                List<ArticleEntity> byCat = articleMapper.findByCategoryExcluding(
                        article.getCategoryId(), articleId, limit);
                if (!byCat.isEmpty()) {
                    return byCat.stream().map(this::mapListVoWithFreshCover).toList();
                }
            }

            // 最终降级：最新文章
            return articleMapper.findLatestArticlesExcluding(articleId, limit)
                    .stream().map(this::mapListVoWithFreshCover).toList();

        } catch (Exception e) {
            log.error("获取相关文章失败: articleId={}", articleId, e);
            return articleMapper.findLatestArticlesExcluding(articleId, limit)
                    .stream().map(this::mapListVoWithFreshCover).toList();
        }
    }

    /**
     * 增加浏览量
     *
     * <p>
     * TODO: 异步更新统计表
     * </p>
     *
     * @param articleId 文章ID
     */
    @Override
    public void incrementViewCount(Long articleId) {
        log.debug("增加浏览量: articleId={}", articleId);

        // 记录 Micrometer 指标
        articleMetrics.recordView();

        // TODO: 异步更新 art_article_stats
    }

    /**
     * 检查文章访问权限
     *
     * <p>
     * 验证规则：
     * </p>
     * <ul>
     * <li>草稿状态：仅作者可见</li>
     * <li>已发布/已归档：公开可见</li>
     * <li>加密文章：需要密码</li>
     * </ul>
     *
     * @param articleId 文章ID
     * @param password  访问密码（可选）
     * @return true 如果允许访问
     */
    @Override
    public boolean checkAccessPermission(Long articleId, String password) {
        ArticleEntity article = baseMapper.selectById(articleId);
        if (article == null) {
            return false;
        }

        // 待实现: 作者权限检查

        // 检查密码保护
        if (StringUtils.isNotBlank(article.getPassword())) {
            return article.getPassword().equals(password);
        }

        // 检查发布状态
        return ArticleStatus.of(article.getStatus()).isPublic();
    }

    /**
     * 分页查询文章列表
     *
     * <p>
     * 支持多种筛选条件：分类、标签、关键词、状态。
     * </p>
     *
     * <p>
     * 使用 {@link BaseServiceImpl#pageWithConverter} 实现，直接转换为 ListVO。
     * </p>
     *
     * @param query 查询参数
     * @return 分页结果
     */
    @Override
    public PageResult<ArticleListVO> pageList(ArticleQueryDTO query) {
        log.info("分页查询文章: current={}, size={}, categoryId={}, tagId={}, keyword={}",
                query.getCurrent(), query.getSize(), query.getCategoryId(),
                query.getTagId(), query.getKeyword());

        // 构造分页对象
        Page<ArticleEntity> page = new Page<>(query.getCurrent(), query.getSize());

        // 构建查询条件
        LambdaQueryWrapper<ArticleEntity> wrapper = buildQueryWrapper(query);

        // 使用 BaseServiceImpl 的 pageWithConverter（Entity -> ListVO 并自动刷新过期封面 URL）
        IPage<ArticleListVO> listVoPage = this.pageWithConverter(page, wrapper, this::mapListVoWithFreshCover);

        // 转换为 PageResult
        return PageResult.of(listVoPage);
    }

    /**
     * 分页查询文章列表（管理端）
     *
     * <p>
     * 与用户端 {@link #pageList(ArticleQueryDTO)} 的区别：
     * </p>
     * <ul>
     * <li>status=null 时查询所有状态的文章（草稿、已发布、已归档）</li>
     * <li>用于管理后台，需要查看所有文章</li>
     * </ul>
     *
     * @param query 查询参数
     * @return 分页结果
     */
    public PageResult<ArticleListVO> pageListForAdmin(ArticleQueryDTO query) {
        log.info("管理端分页查询文章: current={}, size={}, status={}, keyword={}",
                query.getCurrent(), query.getSize(), query.getStatus(), query.getKeyword());

        // 构造分页对象
        Page<ArticleEntity> page = new Page<>(query.getCurrent(), query.getSize());

        // 构建查询条件（管理端版本）
        LambdaQueryWrapper<ArticleEntity> wrapper = buildQueryWrapperForAdmin(query);

        // 使用 BaseServiceImpl 的 pageWithConverter（Entity -> ListVO 并自动刷新过期封面 URL）
        IPage<ArticleListVO> listVoPage = this.pageWithConverter(page, wrapper, this::mapListVoWithFreshCover);

        // 转换为 PageResult
        return PageResult.of(listVoPage);
    }

    /**
     * 构建查询条件（抽取为私有方法，提高可维护性）
     */
    private LambdaQueryWrapper<ArticleEntity> buildQueryWrapper(ArticleQueryDTO query) {
        LambdaQueryWrapper<ArticleEntity> wrapper = new LambdaQueryWrapper<>();

        // 基础条件：未删除
        wrapper.eq(ArticleEntity::getIsDeleted, 0);

        // 状态筛选（默认只查已发布）
        if (query.getStatus() != null) {
            wrapper.eq(ArticleEntity::getStatus, query.getStatus());
        } else {
            // 用户端默认只查询已发布
            wrapper.eq(ArticleEntity::getStatus, ArticleStatus.PUBLISHED.getCode());
        }

        // 分类筛选
        if (query.getCategoryId() != null) {
            wrapper.eq(ArticleEntity::getCategoryId, query.getCategoryId());
        }

        // 作者筛选
        if (query.getAuthorId() != null) {
            wrapper.eq(ArticleEntity::getAuthorId, query.getAuthorId());
        }

        // 关键词搜索（标题 + 摘要）
        if (StringUtils.isNotBlank(query.getKeyword())) {
            wrapper.and(w -> w
                    .like(ArticleEntity::getTitle, query.getKeyword())
                    .or()
                    .like(ArticleEntity::getSummary, query.getKeyword()));
        }

        // 标签筛选（art_article_tag 为物理关联中间表，无 is_deleted 列）
        if (query.getTagId() != null) {
            wrapper.inSql(ArticleEntity::getId,
                    "SELECT article_id FROM art_article_tag WHERE tag_id = " + query.getTagId());
        }

        // 排序：置顶优先，然后按发布时间倒序
        wrapper.orderByDesc(ArticleEntity::getIsTop, ArticleEntity::getPublishTime);

        return wrapper;
    }

    /**
     * 构建查询条件（管理端版本）
     *
     * <p>
     * 与用户端版本的区别：status=null 时不添加状态过滤，查询所有状态。
     * </p>
     */
    private LambdaQueryWrapper<ArticleEntity> buildQueryWrapperForAdmin(ArticleQueryDTO query) {
        LambdaQueryWrapper<ArticleEntity> wrapper = new LambdaQueryWrapper<>();

        // 基础条件：未删除
        wrapper.eq(ArticleEntity::getIsDeleted, 0);

        // 状态筛选（管理端：status=null 时不过滤）
        if (query.getStatus() != null) {
            wrapper.eq(ArticleEntity::getStatus, query.getStatus());
        }
        // else: 不添加状态条件，查询所有状态

        // 分类筛选
        if (query.getCategoryId() != null) {
            wrapper.eq(ArticleEntity::getCategoryId, query.getCategoryId());
        }

        // 作者筛选
        if (query.getAuthorId() != null) {
            wrapper.eq(ArticleEntity::getAuthorId, query.getAuthorId());
        }

        // 关键词搜索（标题 + 摘要）
        if (StringUtils.isNotBlank(query.getKeyword())) {
            wrapper.and(w -> w
                    .like(ArticleEntity::getTitle, query.getKeyword())
                    .or()
                    .like(ArticleEntity::getSummary, query.getKeyword()));
        }

        // 标签筛选（art_article_tag 为物理关联中间表，无 is_deleted 列）
        if (query.getTagId() != null) {
            wrapper.inSql(ArticleEntity::getId,
                    "SELECT article_id FROM art_article_tag WHERE tag_id = " + query.getTagId());
        }

        // 排序：置顶优先，然后按发布时间倒序
        wrapper.orderByDesc(ArticleEntity::getIsTop, ArticleEntity::getPublishTime);

        return wrapper;
    }

    // ========== Micrometer 指标查询方法 ==========

    /**
     * 获取文章总数（供 ArticleMetrics 使用）
     *
     * @return 文章总数
     */
    public long getMetricTotalCount() {
        return baseMapper.selectCount(null);
    }

    /**
     * 获取已发布文章数（供 ArticleMetrics 使用）
     *
     * @return 已发布文章数
     */
    public long getMetricPublishedCount() {
        return baseMapper.selectCount(
                new LambdaQueryWrapper<ArticleEntity>()
                        .eq(ArticleEntity::getStatus, ArticleStatus.PUBLISHED.getCode()));
    }

    /**
     * 构建用于向量化的文章文本
     *
     * <p>
     * 与 {@code ArticleEmbeddingHandler.buildEmbeddingText} 保持一致：
     * <ul>
     *   <li>标题 ×3（加权）</li>
     *   <li>摘要</li>
     *   <li>正文前 500 字</li>
     * </ul>
     * </p>
     *
     * @param article 文章实体
     * @return 拼接后的文本，用于调用 {@link TextEmbeddingService#embed}
     */
    private String buildEmbeddingText(ArticleEntity article) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.isNotBlank(article.getTitle())) {
            // 标题重复 3 次以加大语义权重（与 ArticleEmbeddingHandler 保持一致）
            String title = article.getTitle() + " ";
            sb.append(title).append(title).append(title);
        }
        if (StringUtils.isNotBlank(article.getSummary())) {
            sb.append(article.getSummary()).append(" ");
        }
        if (StringUtils.isNotBlank(article.getContent())) {
            sb.append(StringUtils.left(article.getContent(), 500));
        }
        return sb.toString().trim();
    }

    /**
     * 7 天有效期（分钟数）：7 * 24 * 60 = 10080
     */
    private static final int DEFAULT_COVER_EXPIRE_MINUTES = 10080;

    /**
     * 转换文章实体为列表 VO，并按需刷新已过期的 S3 预签名封面图 URL
     *
     * @param entity 文章实体
     * @return 保证封面 URL 有效的文章列表 VO
     */
    private ArticleListVO mapListVoWithFreshCover(ArticleEntity entity) {
        ArticleListVO vo = converter.entityToListVo(entity);
        if (vo != null) {
            vo.setCoverImage(resolveFreshCoverImage(vo.getCoverImageId(), vo.getCoverImage()));
        }
        return vo;
    }

    /**
     * 检查封面图 S3 预签名 URL 是否已过期，若过期则通过事件总线同步刷新并返回新 URL
     *
     * @param coverImageId 封面图文件 ID
     * @param coverImage   当前封面图 URL
     * @return 有效的封面图 URL
     */
    private String resolveFreshCoverImage(String coverImageId, String coverImage) {
        if (StringUtils.isBlank(coverImageId) || !PresignedUrlUtils.isPresignedUrlExpired(coverImage)) {
            return coverImage;
        }
        try {
            Long fileId = Long.parseLong(coverImageId);
            FileAccessUrlRefreshRequestEvent requestEvent = new FileAccessUrlRefreshRequestEvent(
                    fileId, DEFAULT_COVER_EXPIRE_MINUTES);
            eventPublisher.publishEvent(requestEvent);
            if (StringUtils.isNotBlank(requestEvent.getRefreshedAccessUrl())) {
                return requestEvent.getRefreshedAccessUrl();
            }
        } catch (Exception e) {
            log.warn("自动刷新文章过期封面URL失败: coverImageId={}, reason={}", coverImageId, e.getMessage());
        }
        return coverImage;
    }
}

