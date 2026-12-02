-- =====================================================================
-- 005_portal_cache_revision.sql
-- 门户缓存版本表（启用 CMS_CONTENT_CACHE_ENABLED 之前必须建好本表）
--
-- 说明：本文件只建表，不插入数据；版本行由 006_snapshot_current_data.sql 写入。
--       重新执行本文件不会重置已有版本（CREATE TABLE IF NOT EXISTS）。
-- =====================================================================
USE enterprise_cms;

CREATE TABLE IF NOT EXISTS cms_portal_cache_revision (
    id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
    article_revision CHAR(36) CHARACTER SET ascii NOT NULL,
    tree_revision CHAR(36) CHARACTER SET ascii NOT NULL,
    CONSTRAINT chk_portal_cache_singleton CHECK (id = 1)
) ENGINE=InnoDB COMMENT='门户文章和分类缓存版本';
