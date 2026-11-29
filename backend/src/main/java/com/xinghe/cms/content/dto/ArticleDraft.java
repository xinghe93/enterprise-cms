package com.xinghe.cms.content.dto;

import com.xinghe.cms.common.exception.BusinessException;
import com.xinghe.cms.common.response.ResultCode;

/** 文章正文写入的数据，标签关联在外层事务中单独编排。 */
public record ArticleDraft(String title, String summary, String content, Long categoryId) {

    /** 文章正文最大字符数（按 Unicode 码点计）。 */
    public static final int MAX_CONTENT_LENGTH = 100_000;

    public ArticleDraft {
        if (!hasText(title) || title.codePointCount(0, title.length()) > 255) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "文章标题不能为空且最多 255 个字符");
        }
        if (summary != null && summary.codePointCount(0, summary.length()) > 1000) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "文章摘要最多 1000 个字符");
        }
        if (!hasText(content) || content.codePointCount(0, content.length()) > MAX_CONTENT_LENGTH) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "文章正文不能为空且最多 100000 个字符");
        }
        if (categoryId == null || categoryId <= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "分类 ID 不合法");
        }
        title = title.strip();
    }

    private static boolean hasText(String value) {
        // The API's non-whitespace check also rejects non-breaking spaces and U+FEFF.
        return value != null && value.codePoints().anyMatch(cp ->
                !Character.isWhitespace(cp) && !Character.isSpaceChar(cp) && cp != 0xFEFF);
    }
}
