package com.xinghe.cms.content.service;

import com.xinghe.cms.common.contract.ArticleState;
import com.xinghe.cms.content.dto.ArticleDraft;
import com.xinghe.cms.content.vo.ArticleDetailVO;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
// 使用 READ_COMMITTED：避免 selectAllForShare 在 REPEATABLE_READ 下给 cms_category 加 supremum 间隙锁
// 阻塞并发新建分类，同时保证 writtenDetail 回读与 FOR SHARE 当前读看到一致的已提交元数据。
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ArticleWriteService {

    private final ArticleAuditOperations operations;

    ArticleWriteService(ArticleAuditOperations operations) {
        this.operations = operations;
    }

    public ArticleDetailVO create(ArticleDraft draft, List<Long> tagIds) {
        return operations.create(draft, tagIds);
    }

    public ArticleDetailVO save(long id, int version, ArticleDraft draft, List<Long> tagIds) {
        return operations.save(id, version, draft, tagIds);
    }

    public void delete(long id, int version) {
        operations.delete(id, version);
    }

    public ArticleState submit(long id, int version) {
        return operations.submit(id, version);
    }
}
