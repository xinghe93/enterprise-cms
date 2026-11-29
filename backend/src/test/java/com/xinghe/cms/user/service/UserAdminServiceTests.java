package com.xinghe.cms.user.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.xinghe.cms.common.contract.CurrentUser;
import com.xinghe.cms.common.contract.RoleRef;
import com.xinghe.cms.common.exception.BusinessException;
import com.xinghe.cms.common.response.ResultCode;
import com.xinghe.cms.permission.service.RoleDirectoryService;
import com.xinghe.cms.security.CurrentUserProvider;
import com.xinghe.cms.security.PasswordHasher;
import com.xinghe.cms.user.dto.UserCreateRequest;
import com.xinghe.cms.user.dto.UserListQuery;
import com.xinghe.cms.user.dto.UserRolesUpdateRequest;
import com.xinghe.cms.user.dto.UserUpdateRequest;
import com.xinghe.cms.user.mapper.DepartmentAdminMapper;
import com.xinghe.cms.user.mapper.UserAdminMapper;
import com.xinghe.cms.user.mapper.row.DepartmentRow;
import com.xinghe.cms.user.mapper.row.UserProfileRow;
import com.xinghe.cms.user.mapper.row.UserRoleRow;
import com.xinghe.cms.user.mapper.row.UserStatusSnapshot;
import com.xinghe.cms.user.vo.UserPageVO;
import com.xinghe.cms.user.vo.UserVO;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * 员工管理服务的事务/契约回归（纯 Mockito，不依赖 MySQL/Redis）。
 *
 * <p>重点：部门祖先链启用校验、唯一键 409、幂等、角色替换的 MANDATORY 事务调用顺序、
 * 分页关键字转义与后代部门过滤。</p>
 */
@ExtendWith(MockitoExtension.class)
class UserAdminServiceTests {

    private static final long USER_ID = 7L;
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 11, 2, 16, 0, 0);
    /** replaceRoles 只用 findStatusForUpdate 判存在，版本字段不参与断言。 */
    private static final UserStatusSnapshot ACTIVE = new UserStatusSnapshot(1, 0L);

    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private UserAdminMapper mapper;
    @Mock
    private DepartmentAdminMapper departmentMapper;
    @Mock
    private PasswordHasher passwordHasher;
    @Mock
    private RoleDirectoryService roleDirectory;
    @Mock
    private CurrentUserProvider currentUserProvider;

    private UserAdminService service;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        UserWriteLocks userWriteLocks = new UserWriteLocks(mapper, currentUserProvider);
        DepartmentAdminService departments = new DepartmentAdminService(
                transactionManager, departmentMapper, new DepartmentAuditedActions(), userWriteLocks);
        service = new UserAdminService(transactionManager, mapper, passwordHasher, roleDirectory,
                new UserAuditedActions(), userWriteLocks, departments);
    }

    private UserProfileRow profile(Long departmentId) {
        return new UserProfileRow(USER_ID, "editor_demo", "演示编辑", departmentId,
                departmentId == null ? null : "研发部门", 1, TIME, TIME);
    }

    private DepartmentRow department(long id, Long parentId, int status) {
        return new DepartmentRow(id, parentId, "DEPT" + id, "部门" + id, 0, status, TIME, TIME);
    }

    @Test
    void createUserHashesPasswordAndReadsBackDatabaseTimestamps() {
        when(currentUserProvider.requireCurrentUser()).thenReturn(new CurrentUser(2L, "admin", null));
        when(passwordHasher.hash("12345678")).thenReturn("pbkdf2$hash");
        when(departmentMapper.findAncestorIds(3L)).thenReturn(List.of(3L, 1L));
        when(departmentMapper.findByIdsForShare(List.of(3L, 1L))).thenReturn(List.of(
                department(1L, null, 1), department(3L, 1L, 1)));
        when(mapper.insertUser("editor_demo", "pbkdf2$hash", "演示编辑", 3L)).thenReturn(1);
        when(mapper.findProfileByUsername("editor_demo")).thenReturn(profile(3L));

        UserVO result = service.createUser(
                new UserCreateRequest("editor_demo", "12345678", "演示编辑", 3L));

        assertEquals("7", result.id());
        assertEquals(List.of(), result.roles());
        assertEquals("2026-11-02T16:00:00.000", result.createdAt());
        InOrder order = inOrder(passwordHasher, mapper, departmentMapper, transactionManager);
        order.verify(passwordHasher).hash("12345678");
        order.verify(transactionManager).getTransaction(any());
        order.verify(mapper).findUserForShare(2L);
        order.verify(departmentMapper).findByIdsForShare(List.of(3L, 1L));
        order.verify(mapper).insertUser("editor_demo", "pbkdf2$hash", "演示编辑", 3L);
        order.verify(transactionManager).commit(any());
        verify(mapper, never()).insertUserRoles(eq(USER_ID), anyList());
    }

    @Test
    void createUserChecksWholeDepartmentChain() {
        when(departmentMapper.findAncestorIds(3L)).thenReturn(List.of(3L, 2L, 1L));
        when(departmentMapper.findByIdsForShare(List.of(3L, 2L, 1L))).thenReturn(List.of(
                department(1L, null, 1), department(2L, 1L, 0), department(3L, 2L, 1)));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.createUser(new UserCreateRequest("u", "12345678", "姓名", 3L)));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        verify(mapper, never()).insertUser(any(), any(), any(), any());
        verify(transactionManager).rollback(any());
    }

    @Test
    void createUserMissingDepartmentReturns404() {
        when(departmentMapper.findAncestorIds(9L)).thenReturn(List.of());

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.createUser(new UserCreateRequest("u", "12345678", "姓名", 9L)));

        assertEquals(ResultCode.NOT_FOUND, exception.getResultCode());
        verify(departmentMapper, never()).findByIdsForShare(anyList());
        verify(mapper, never()).insertUser(any(), any(), any(), any());
    }

    @Test
    void duplicateUsernameMapsTo409Not500() {
        when(passwordHasher.hash("12345678")).thenReturn("pbkdf2$hash");
        when(mapper.insertUser(any(), any(), any(), any()))
                .thenThrow(new DuplicateKeyException("uk_user_username"));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.createUser(new UserCreateRequest("dup", "12345678", "姓名", null)));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        verify(transactionManager).rollback(any());
    }

    @Test
    void updateUserKeepsExistingDisabledDepartmentReference() {
        when(mapper.findProfileForUpdate(USER_ID)).thenReturn(profile(3L));
        when(mapper.updateProfile(USER_ID, "新姓名", 3L)).thenReturn(1);
        when(mapper.findProfileById(USER_ID)).thenReturn(new UserProfileRow(
                USER_ID, "editor_demo", "新姓名", 3L, "研发部门", 1, TIME, TIME));

        UserVO result = service.updateUser(USER_ID, new UserUpdateRequest("新姓名", 3L));

        assertEquals("新姓名", result.realName());
        assertEquals("3", result.departmentId());
        // 原引用不变：不检查祖先链，允许保留已停用部门。
        verifyNoInteractions(departmentMapper);
        verify(mapper).updateProfile(USER_ID, "新姓名", 3L);
    }

    @Test
    void updateUserNewDepartmentRequiresEnabledAncestors() {
        when(mapper.findProfileForUpdate(USER_ID)).thenReturn(profile(1L));
        when(departmentMapper.findAncestorIds(2L)).thenReturn(List.of(2L, 3L));
        when(departmentMapper.findByIdsForShare(List.of(2L, 3L))).thenReturn(List.of(
                department(2L, 3L, 1), department(3L, null, 0)));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.updateUser(USER_ID, new UserUpdateRequest("新姓名", 2L)));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        verify(mapper, never()).updateProfile(any(), any(), any());
    }

    @Test
    void updateUserRejectsDepartmentMovedOutsideCandidateChain() {
        when(mapper.findProfileForUpdate(USER_ID)).thenReturn(profile(null));
        when(departmentMapper.findAncestorIds(2L)).thenReturn(List.of(2L, 3L));
        when(departmentMapper.findByIdsForShare(List.of(2L, 3L))).thenReturn(List.of(
                department(2L, 4L, 1), department(3L, null, 1)));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.updateUser(USER_ID, new UserUpdateRequest("新姓名", 2L)));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        verify(mapper, never()).updateProfile(any(), any(), any());
        verify(transactionManager).rollback(any());
    }

    /** 数据库外键冲突仍按契约转 409。 */
    @Test
    void updateUserForeignKeyConflictMapsTo409() {
        when(mapper.findProfileForUpdate(USER_ID)).thenReturn(profile(1L));
        when(departmentMapper.findAncestorIds(2L)).thenReturn(List.of(2L));
        when(departmentMapper.findByIdsForShare(List.of(2L))).thenReturn(List.of(department(2L, null, 1)));
        doThrow(new DataIntegrityViolationException("fk_user_department"))
                .when(mapper).updateProfile(USER_ID, "新姓名", 2L);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.updateUser(USER_ID, new UserUpdateRequest("新姓名", 2L)));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        verify(transactionManager).rollback(any());
    }

    @Test
    void updateUserMissingUserReturns404() {
        when(mapper.findProfileForUpdate(USER_ID)).thenReturn(null);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.updateUser(USER_ID, new UserUpdateRequest("新姓名", null)));

        assertEquals(ResultCode.NOT_FOUND, exception.getResultCode());
        verify(transactionManager).rollback(any());
    }

    @Test
    void replaceRolesValidatesThenReplacesInOneTransaction() {
        when(currentUserProvider.requireCurrentUser()).thenReturn(new CurrentUser(2L, "admin", null));
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(roleDirectory.lockAssignableRoles(List.of(2L, 3L))).thenReturn(List.of(
                new RoleRef(2L, "EDITOR", "内容编辑"), new RoleRef(3L, "REVIEWER", "审核员")));
        when(mapper.findRoleIdsByUserId(USER_ID)).thenReturn(List.of(1L, 2L));

        service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of(3L, 2L)));

        InOrder order = inOrder(mapper, roleDirectory, transactionManager);
        order.verify(mapper).findUserForShare(2L);
        order.verify(mapper).findStatusForUpdate(USER_ID);
        order.verify(roleDirectory).lockAssignableRoles(List.of(2L, 3L));
        order.verify(mapper).deleteUserRole(USER_ID, 1L);
        order.verify(mapper).insertUserRoles(USER_ID, List.of(3L));
        verify(mapper, never()).deleteUserRole(USER_ID, 2L);
        order.verify(transactionManager).commit(any());
    }

    @Test
    void replaceRolesForNewUserInsertsWithoutRangeDelete() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(roleDirectory.lockAssignableRoles(List.of(2L)))
                .thenReturn(List.of(new RoleRef(2L, "EDITOR", "内容编辑")));
        when(mapper.findRoleIdsByUserId(USER_ID)).thenReturn(List.of());

        service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of(2L)));

        verify(mapper, never()).deleteUserRole(any(), any());
        verify(mapper).insertUserRoles(USER_ID, List.of(2L));
    }

    @Test
    void replaceRolesSameSetStillValidatesButDoesNotRewrite() {
        when(currentUserProvider.requireCurrentUser()).thenReturn(new CurrentUser(USER_ID, "admin", null));
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(roleDirectory.lockAssignableRoles(List.of(2L)))
                .thenReturn(List.of(new RoleRef(2L, "EDITOR", "内容编辑")));
        when(mapper.findRoleIdsByUserId(USER_ID)).thenReturn(List.of(2L));

        service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of(2L)));

        verify(roleDirectory).lockAssignableRoles(List.of(2L));
        verify(mapper, never()).findUserForShare(any());
        verify(mapper, never()).deleteUserRole(any(), any());
        verify(mapper, never()).insertUserRoles(any(), anyList());
    }

    @Test
    void replaceRolesDisabledRoleRollsBackWithoutWrites() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(roleDirectory.lockAssignableRoles(List.of(2L)))
                .thenThrow(new BusinessException(ResultCode.CONFLICT, "角色已停用"));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of(2L))));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        verify(mapper, never()).deleteUserRole(any(), any());
        verify(transactionManager).rollback(any());
    }

    @Test
    void replaceRolesMissingUserReturns404() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(null);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of())));

        assertEquals(ResultCode.NOT_FOUND, exception.getResultCode());
        verifyNoInteractions(roleDirectory);
    }

    @Test
    void replaceRolesRemovingLastActiveAdminReturns409BeforeLockingTargetRoles() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(mapper.findUserRoleIdByCode(USER_ID, "ADMIN")).thenReturn(1L);
        when(mapper.lockRoleByCodeForUpdate("ADMIN")).thenReturn(1L);
        when(mapper.countOtherActiveUsersWithRoleCode("ADMIN", USER_ID)).thenReturn(0L);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of(2L))));

        assertEquals(ResultCode.CONFLICT, exception.getResultCode());
        assertEquals("系统至少保留一名启用的管理员", exception.getMessage());
        InOrder order = inOrder(mapper);
        order.verify(mapper).findStatusForUpdate(USER_ID);
        order.verify(mapper).findUserRoleIdByCode(USER_ID, "ADMIN");
        order.verify(mapper).lockRoleByCodeForUpdate("ADMIN");
        order.verify(mapper).countOtherActiveUsersWithRoleCode("ADMIN", USER_ID);
        verifyNoInteractions(roleDirectory);
        verify(mapper, never()).deleteUserRole(any(), any());
        verify(transactionManager).rollback(any());
    }

    @Test
    void replaceRolesRemovingAdminSucceedsWhenAnotherActiveAdminExists() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(mapper.findUserRoleIdByCode(USER_ID, "ADMIN")).thenReturn(1L);
        when(mapper.lockRoleByCodeForUpdate("ADMIN")).thenReturn(1L);
        when(mapper.countOtherActiveUsersWithRoleCode("ADMIN", USER_ID)).thenReturn(1L);
        when(roleDirectory.lockAssignableRoles(List.of(2L)))
                .thenReturn(List.of(new RoleRef(2L, "EDITOR", "内容编辑")));
        when(mapper.findRoleIdsByUserId(USER_ID)).thenReturn(List.of(1L));

        service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of(2L)));

        verify(mapper).deleteUserRole(USER_ID, 1L);
        verify(mapper).insertUserRoles(USER_ID, List.of(2L));
        verify(transactionManager).commit(any());
    }

    @Test
    void replaceRolesRemovingAdminFromDisabledUserDoesNotRequireOtherActiveAdmin() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(new UserStatusSnapshot(0, 1L));
        when(mapper.findUserRoleIdByCode(USER_ID, "ADMIN")).thenReturn(1L);
        when(roleDirectory.lockAssignableRoles(List.of())).thenReturn(List.of());
        when(mapper.findRoleIdsByUserId(USER_ID)).thenReturn(List.of(1L));

        service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of()));

        verify(mapper, never()).lockRoleByCodeForUpdate(any());
        verify(mapper).deleteUserRole(USER_ID, 1L);
    }

    @Test
    void listUsersEscapesWildcardsAndFiltersWholeSubtree() {
        when(mapper.findDescendantDepartmentIds(2L)).thenReturn(List.of(2L, 5L));
        when(mapper.countUsers("%a!%b!_c%", List.of(2L, 5L), null)).thenReturn(11L);
        when(mapper.findUsersPage("%a!%b!_c%", List.of(2L, 5L), null, 10L, 10L))
                .thenReturn(List.of(profile(2L)));
        when(mapper.findRolesByUserIds(List.of(USER_ID))).thenReturn(List.of(
                new UserRoleRow(USER_ID, 3L, "EDITOR", "内容编辑", 0)));

        UserPageVO page = service.listUsers(new UserListQuery(2L, 10L, "a%b_c", 2L, null));

        assertEquals(1, page.records().size());
        assertEquals("3", page.records().get(0).roles().get(0).id());
        assertEquals(0, page.records().get(0).roles().get(0).status());
        assertEquals(11L, page.total());
    }

    @Test
    void listUsersOutOfBoundsPageShortCircuitsDataQueryAndKeepsRealTotal() {
        when(mapper.countUsers(null, null, null)).thenReturn(5L);

        UserPageVO page = service.listUsers(new UserListQuery(1_000_001L, 10L, null, null, null));

        assertEquals(List.of(), page.records());
        assertEquals(5L, page.total());
        assertEquals(1_000_001L, page.current());
        assertEquals(10L, page.size());
        verify(mapper, never()).findUsersPage(any(), any(), any(), anyLong(), anyLong());
        verify(mapper, never()).findRolesByUserIds(anyList());
    }

    @Test
    void listUsersWithUnknownDepartmentReturnsEmptyPage() {
        when(mapper.findDescendantDepartmentIds(99L)).thenReturn(List.of());

        UserPageVO page = service.listUsers(new UserListQuery(1L, 10L, null, 99L, null));

        assertEquals(List.of(), page.records());
        assertEquals(0L, page.total());
        verify(mapper, never()).countUsers(any(), any(), any());
    }

    @Test
    void listUsersPassesStatusFilterAndTrimsKeyword() {
        when(mapper.countUsers("%abc%", null, 1)).thenReturn(0L);

        service.listUsers(new UserListQuery(1L, 10L, "  abc  ", null, 1));

        ArgumentCaptor<String> pattern = ArgumentCaptor.forClass(String.class);
        verify(mapper).countUsers(pattern.capture(), eq(null), eq(1));
        assertEquals("%abc%", pattern.getValue());
        // total 为 0 时必须跳过数据页查询，不能拿着空结果再扫一次库。
        verify(mapper, never()).findUsersPage(any(), any(), any(), anyLong(), anyLong());
    }

    /** 契约 8.1：roleIds 为空即清空全部角色——必须真正删除现有关联，不能静默跳过。 */
    @Test
    void replaceRolesWithEmptyListDeletesExistingRoles() {
        when(mapper.findStatusForUpdate(USER_ID)).thenReturn(ACTIVE);
        when(roleDirectory.lockAssignableRoles(List.of())).thenReturn(List.of());
        when(mapper.findRoleIdsByUserId(USER_ID)).thenReturn(List.of(2L));

        service.replaceRoles(USER_ID, new UserRolesUpdateRequest(List.of()));

        verify(mapper).deleteUserRole(USER_ID, 2L);
        verify(mapper, never()).insertUserRoles(any(), anyList());
        verify(transactionManager).commit(any());
    }

    @Test
    void getUserMissingReturns404() {
        when(mapper.findProfileById(USER_ID)).thenReturn(null);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.getUser(USER_ID));

        assertEquals(ResultCode.NOT_FOUND, exception.getResultCode());
    }
}
