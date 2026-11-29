package com.xinghe.cms.content.service;

import com.xinghe.cms.common.enums.ArticleStatus;
import com.xinghe.cms.common.exception.BusinessException;
import com.xinghe.cms.common.response.ResultCode;
import com.xinghe.cms.content.mapper.PortalCacheMapper;
import com.xinghe.cms.content.mapper.PortalCacheMapper.ArticleStamp;
import com.xinghe.cms.content.vo.ArticleDetailVO;
import com.xinghe.cms.content.vo.ArticleSummaryVO;
import com.xinghe.cms.content.vo.CategoryVO;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PortalContentCache implements InitializingBean {

    private static final Logger LOG = LoggerFactory.getLogger(PortalContentCache.class);
    private static final String PREFIX = "cms:portal-cache:v1:";
    private static final Duration ARTICLE_TTL = Duration.ofMinutes(5);
    private static final Duration TREE_TTL = Duration.ofMinutes(10);
    private static final int MAX_CACHE_ENTRY_BYTES = 256 * 1024;
    private static final int MYSQL_TABLE_NOT_FOUND = 1146;
    private static final String MISSING_REVISION = "缺少门户缓存版本，请先执行 005_portal_cache_revision.sql";

    private final PortalCacheMapper mapper;
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final JavaType articleType;
    private final JavaType treeType;
    private final boolean enabled;
    private final TransactionOperations readSnapshot;

    @Autowired
    public PortalContentCache(PortalCacheMapper mapper, StringRedisTemplate redis, JsonMapper json,
            PlatformTransactionManager transactionManager,
            @Value("${cms.content-cache.enabled:false}") boolean enabled) {
        this(mapper, redis, json, readSnapshotTemplate(transactionManager), enabled);
    }

    PortalContentCache(PortalCacheMapper mapper, StringRedisTemplate redis, JsonMapper json, boolean enabled) {
        this(mapper, redis, json, TransactionOperations.withoutTransaction(), enabled);
    }

    private PortalContentCache(PortalCacheMapper mapper, StringRedisTemplate redis, JsonMapper json,
            TransactionOperations readSnapshot, boolean enabled) {
        this.mapper = mapper;
        this.redis = redis;
        this.json = json;
        this.readSnapshot = readSnapshot;
        this.enabled = enabled;
        articleType = json.constructType(CachedArticle.class);
        treeType = json.getTypeFactory().constructCollectionType(List.class, CategoryVO.class);
    }

    private static TransactionOperations readSnapshotTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return template;
    }

    @Override
    public void afterPropertiesSet() {
        if (!enabled) {
            return;
        }
        try {
            if (mapper.treeRevision() == null) {
                throw new IllegalStateException(MISSING_REVISION);
            }
        } catch (DataAccessException ex) {
            throw new IllegalStateException("无法读取 MySQL 门户缓存版本，请检查迁移和数据库连接", ex);
        }
    }

    // Cache JSON keeps the article nested. The HTTP representation remains @JsonUnwrapped.
    record CachedArticle(ArticleSummaryVO article, String content) {
        ArticleDetailVO toDetail() {
            return new ArticleDetailVO(article, content);
        }
    }

    private record LoadedEntry<T>(String key, T value, boolean cacheable) {
    }

    private record RedisLookup<T>(T value, boolean hit, boolean failed) {
        static <T> RedisLookup<T> hit(T value) {
            return new RedisLookup<>(value, true, false);
        }

        static <T> RedisLookup<T> miss() {
            return new RedisLookup<>(null, false, false);
        }

        static <T> RedisLookup<T> error() {
            return new RedisLookup<>(null, false, true);
        }
    }

    ArticleDetailVO article(long id, Supplier<ArticleDetailVO> load) {
        if (!canReadCache()) {
            return inReadSnapshot(load);
        }
        // 先单条查询核对状态/版本后立即释放连接，避免在 Redis get 期间持有 MySQL 事务连接。
        ArticleStamp stamp = mapper.articleStamp(id);
        if (stamp == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "文章不存在");
        }
        if (stamp.revision() == null) {
            return inReadSnapshot(load);
        }
        String key = articleKey(id, stamp);
        RedisLookup<CachedArticle> lookup = readFromRedis(key, articleType,
                candidate -> matchesArticle(candidate, id, stamp));
        if (lookup.hit()) {
            return lookup.value().toDetail();
        }
        if (lookup.failed()) {
            return inReadSnapshot(load);
        }

        // 未命中时开启短 REPEATABLE_READ 只读快照，在同一 MVCC 快照内重读 stamp 与详情后立刻释放连接。
        LoadedEntry<CachedArticle> loaded = inReadSnapshot(() -> {
            ArticleStamp freshStamp = mapper.articleStamp(id);
            if (freshStamp == null) {
                throw new BusinessException(ResultCode.NOT_FOUND, "文章不存在");
            }
            ArticleDetailVO detail = load.get();
            CachedArticle value = new CachedArticle(detail.article(), detail.content());
            boolean cacheable = freshStamp.revision() != null && matchesArticle(value, id, freshStamp);
            String freshKey = cacheable ? articleKey(id, freshStamp) : null;
            return new LoadedEntry<>(freshKey, value, cacheable);
        });
        if (loaded.cacheable()) {
            writeToRedis(loaded.key(), loaded.value(), ARTICLE_TTL);
        }
        return loaded.value().toDetail();
    }

    public List<CategoryVO> categoryTree(Supplier<List<CategoryVO>> load) {
        if (!canReadCache()) {
            return inReadSnapshot(load);
        }
        // 先单条读取版本号后立即释放连接，Redis get/set 均在事务外执行。
        String revision = mapper.treeRevision();
        if (revision == null) {
            return inReadSnapshot(load);
        }
        String key = treeKey(revision);
        RedisLookup<List<CategoryVO>> lookup = readFromRedis(key, treeType, tree -> true);
        if (lookup.hit()) {
            return lookup.value();
        }
        if (lookup.failed()) {
            return inReadSnapshot(load);
        }

        LoadedEntry<List<CategoryVO>> loaded = inReadSnapshot(() -> {
            String freshRevision = mapper.treeRevision();
            List<CategoryVO> tree = load.get();
            boolean cacheable = freshRevision != null && tree != null;
            String freshKey = cacheable ? treeKey(freshRevision) : null;
            return new LoadedEntry<>(freshKey, tree, cacheable);
        });
        if (loaded.cacheable()) {
            writeToRedis(loaded.key(), loaded.value(), TREE_TTL);
        }
        return loaded.value();
    }

    private <T> RedisLookup<T> readFromRedis(String key, JavaType type, Predicate<T> valid) {
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                T result = json.readValue(cached, type);
                if (result != null && valid.test(result)) {
                    LOG.debug("门户业务缓存命中");
                    return RedisLookup.hit(result);
                }
            }
            return RedisLookup.miss();
        } catch (DataAccessException ex) {
            LOG.debug("门户缓存读取失败：{}", ex.getClass().getSimpleName());
            return RedisLookup.error();
        } catch (JacksonException ex) {
            LOG.debug("门户缓存解码失败：{}", ex.getClass().getSimpleName());
            return RedisLookup.miss();
        }
    }

    private void writeToRedis(String key, Object value, Duration ttl) {
        try {
            byte[] payload = json.writeValueAsBytes(value);
            if (payload.length <= MAX_CACHE_ENTRY_BYTES) {
                redis.opsForValue().set(key, new String(payload, StandardCharsets.UTF_8), ttl);
            }
        } catch (DataAccessException | JacksonException ex) {
            LOG.debug("门户缓存写入失败：{}", ex.getClass().getSimpleName());
        }
    }

    private <T> T inReadSnapshot(Supplier<T> action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return action.get();
        }
        return readSnapshot.execute(status -> action.get());
    }

    private static String articleKey(long id, ArticleStamp stamp) {
        return PREFIX + "article:" + id + ":" + stamp.revision() + ":" + stamp.version();
    }

    private static String treeKey(String revision) {
        return PREFIX + "category-tree:" + revision;
    }

    private static boolean matchesArticle(CachedArticle value, long id, ArticleStamp stamp) {
        ArticleSummaryVO article = value.article();
        return article != null && value.content() != null && Long.toString(id).equals(article.id())
                && article.status() == ArticleStatus.PUBLISHED && "ALL".equals(article.visibility())
                && article.version() == stamp.version() && Objects.equals(article.authorName(), stamp.authorName());
    }

    private boolean canReadCache() {
        return enabled && (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly());
    }

    void invalidateCategoryTree() {
        invalidate(false, true);
    }

    void invalidateArticleDetails() {
        invalidate(true, false);
    }

    void invalidateCategoryMetadata() {
        invalidate(true, true);
    }

    private void invalidate(boolean article, boolean tree) {
        // Acquire the revision row after business writes, once even for a batch of articles.
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            if (synchronization instanceof RevisionUpdate update) {
                update.article |= article;
                update.tree |= tree;
                return;
            }
        }
        TransactionSynchronizationManager.registerSynchronization(new RevisionUpdate(article, tree));
    }

    private final class RevisionUpdate implements TransactionSynchronization {
        private boolean article;
        private boolean tree;

        private RevisionUpdate(boolean article, boolean tree) {
            this.article = article;
            this.tree = tree;
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            int updated;
            try {
                updated = mapper.advanceRevisions(article ? UUID.randomUUID().toString() : null,
                        tree ? UUID.randomUUID().toString() : null);
            } catch (DataAccessException ex) {
                // A node can write before 005 is installed, but only if it cannot serve cache hits.
                if (!enabled && ex.getMostSpecificCause() instanceof SQLException sql
                        && sql.getErrorCode() == MYSQL_TABLE_NOT_FOUND) {
                    return;
                }
                throw ex;
            }
            if (updated != 1) {
                throw new IllegalStateException(MISSING_REVISION);
            }
        }
    }
}
