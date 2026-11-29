package com.xinghe.cms.permission.service.impl;

import com.xinghe.cms.log.aspect.AuditLogAspect;
import com.xinghe.cms.log.annotation.AuditLog;
import org.springframework.stereotype.Component;

/**
 * 角色写操作的审计接线（评审 P2）。
 *
 * <p>背景：启停接口与角色权限全量替换的契约都要求"重复设置同一状态 / 全量替换
 * 相同有效集合均按幂等返回 200，不重复写库"（协作约定 8.1）。这些路径
 * <b>没有发生状态变更</b>，如果审计切面仍然包住整个服务方法，切面会在提交前
 * 写入 SUCCESS——一旦这条审计写入失败，本应 200 的幂等请求反而失败。因此审计
 * 只能挂在"确实发生变更"的路径上，而 {@link AuditLogAspect} 没有条件跳过
 * 机制，{@code @AuditLog} 直接标注在服务方法上无法区分有无写入。</p>
 *
 * <p>做法：服务方法先完成校验（400/404/409）与幂等集合比较，只在
 * <b>确实发生变更</b>时才经 Spring 代理调用本类方法——切面在<b>进入时</b>
 * 注册事务同步器，{@code beforeCommit} 阶段随业务事务一起写 SUCCESS；审计写入
 * 失败则整个事务回滚（此时确实变了，回滚 + 报错符合"绝不出现业务生效但审计
 * 缺失"）。无状态变更路径在调用本类方法之前就已返回，不会产生任何审计记录。</p>
 *
 * <p><b>实际写库操作均包在受审计代理内</b>：
 * {@link RoleAdminServiceImpl#setStatus} 的状态更新以 {@link Runnable} 传入
 * {@link #roleStatusChanged(Runnable)}，{@link RolePermissionServiceImpl#replacePermissions}
 * 的删旧 / 插新以 {@link Runnable} 传入 {@link #rolePermissionsChanged(Runnable)}，
 * 在代理方法内部执行。这样切面在写库之前就已注册好事务同步器：写库抛异常时事务回滚，
 * 切面仍能用独立新事务补记 {@code FAILURE}，且 {@code durationMs} 统计的是真实写库耗时。
 * 创建与修改必然产生状态变更，{@code @AuditLog} 仍直接标注在服务方法上，不经过本类。</p>
 */
@Component
public class RoleWriteAuditMarker {

    /**
     * 启停状态变更的审计代理：调用即表示本次事务中角色状态确实需要变更。
     * 实际 UPDATE 以 {@code writeAction} 传入并在受 {@code @AuditLog} 环绕的代理内执行，
     * 保证写入正常时随事务提交写 {@code role.status / SUCCESS}、写入抛错时事务回滚后补记
     * {@code role.status / FAILURE}，且耗时统计覆盖真实写库过程。
     */
    @AuditLog(operation = "role.status")
    public void roleStatusChanged(Runnable writeAction) {
        writeAction.run();
    }

    /**
     * 角色权限集合变更的审计代理（评审 P2）：调用即表示本次事务中角色权限关联
     * 集合已发生变化（并非幂等的相同集合）。<b>实际差集写入以 {@code writeAction}
     * 传入，在本方法（受 {@code @AuditLog} 环绕的代理）内部执行</b>——切面在
     * 进入时先注册事务同步器，再执行写入，因此：
     * <ul>
     *   <li>写入正常返回：{@code beforeCommit} 随业务事务写
     *       {@code role.assign-permission / SUCCESS}；</li>
     *   <li>写入任一步抛异常：异常经代理冒泡到切面（{@code thrown=true} 后原样
     *       抛出），业务事务回滚，{@code afterCompletion} 用独立新事务补记
     *       {@code role.assign-permission / FAILURE}，不吞异常。</li>
     * </ul>
     *
     * <p>仅供 {@link RolePermissionServiceImpl#replacePermissions} 在校验通过、
     * 差集非空、经 Spring 代理调用；幂等（相同集合、差集均为空）路径在服务端
     * 早返、不调用本方法，不产生审计记录。404/409 校验失败也发生在本方法之前，
     * 切面未进入，不产生 FAILURE 审计（与 role.status 既有语义一致）。</p>
     *
     * @param writeAction 差集删除 / 插入动作，在受审计代理内部执行
     */
    @AuditLog(operation = "role.assign-permission")
    public void rolePermissionsChanged(Runnable writeAction) {
        writeAction.run();
    }
}
