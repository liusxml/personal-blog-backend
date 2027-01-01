package com.blog.article.infrastructure.vector;

import com.blog.ai.api.service.TextEmbeddingService;
import com.blog.article.api.enums.ArticleStatus;
import com.blog.article.domain.entity.ArticleEntity;
import com.blog.article.infrastructure.mapper.ArticleMapper;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ArticleEmbeddingHandler 离线单元测试（防止草稿/加密/归档文章泄漏到公网 RAG）
 *
 * @author liusxml
 * @since 1.8.0
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ArticleEmbeddingHandler 公开可见性守门测试")
class ArticleEmbeddingHandlerTest {

    @Mock
    private TextEmbeddingService embeddingService;

    @Mock
    private EmbeddingStore<TextSegment> embeddingStore;

    @Mock
    private ArticleMapper articleMapper;

    @InjectMocks
    private ArticleEmbeddingHandler handler;

    @Test
    @DisplayName("草稿文章不应写入向量库，且应清理已有旧向量")
    void draftArticleShouldBeRemovedAndNotEmbedded() {
        ArticleEntity draft = new ArticleEntity();
        draft.setId(101L);
        draft.setTitle("未发布草稿");
        draft.setContent("私密草稿正文");
        draft.setStatus(ArticleStatus.DRAFT.getCode());
        when(articleMapper.selectById(101L)).thenReturn(draft);

        handler.generateAndSaveSync(101L);

        verifyNoInteractions(embeddingService);
        verify(embeddingStore).removeAll(any(Filter.class));
    }

    @Test
    @DisplayName("密码保护文章即使已发布也不应写入向量库，且应清理已有旧向量")
    void passwordProtectedArticleShouldBeRemovedAndNotEmbedded() {
        ArticleEntity protectedArticle = new ArticleEntity();
        protectedArticle.setId(102L);
        protectedArticle.setTitle("加密文章");
        protectedArticle.setContent("敏感内容");
        protectedArticle.setStatus(ArticleStatus.PUBLISHED.getCode());
        protectedArticle.setPassword("secret123");
        when(articleMapper.selectById(102L)).thenReturn(protectedArticle);

        handler.generateAndSaveSync(102L);

        verifyNoInteractions(embeddingService);
        verify(embeddingStore).removeAll(any(Filter.class));
    }

    @Test
    @DisplayName("归档文章不应写入向量库，且应清理已有旧向量")
    void archivedArticleShouldBeRemovedAndNotEmbedded() {
        ArticleEntity archived = new ArticleEntity();
        archived.setId(103L);
        archived.setTitle("归档文章");
        archived.setContent("旧内容");
        archived.setStatus(ArticleStatus.ARCHIVED.getCode());
        when(articleMapper.selectById(103L)).thenReturn(archived);

        handler.generateAndSaveSync(103L);

        verifyNoInteractions(embeddingService);
        verify(embeddingStore).removeAll(any(Filter.class));
    }

    @Test
    @DisplayName("公开已发布且无密码文章应正常向量化并双写 Qdrant 与 MySQL")
    void publicPublishedArticleShouldBeEmbedded() {
        ArticleEntity published = new ArticleEntity();
        published.setId(104L);
        published.setTitle("公开技术文章");
        published.setSummary("摘要");
        published.setContent("公开正文内容");
        published.setStatus(ArticleStatus.PUBLISHED.getCode());
        published.setPassword(null);

        when(articleMapper.selectById(104L)).thenReturn(published);
        when(embeddingService.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f});

        handler.generateAndSaveSync(104L);

        verify(embeddingService).embed(anyString());
        verify(embeddingStore).removeAll(any(Filter.class));
        verify(embeddingStore).add(any(Embedding.class), any(TextSegment.class));
        verify(articleMapper).updateEmbedding(eq(104L), anyString());
    }
}
