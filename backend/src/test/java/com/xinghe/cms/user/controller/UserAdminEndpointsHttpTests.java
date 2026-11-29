package com.xinghe.cms.user.controller;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xinghe.cms.common.contract.AuthorizationSnapshot;
import com.xinghe.cms.common.exception.BusinessException;
import com.xinghe.cms.common.response.ResultCode;
import com.xinghe.cms.log.service.AuditLogWriter;
import com.xinghe.cms.permission.service.AuthorizationQueryService;
import com.xinghe.cms.security.AuthSessionService;
import com.xinghe.cms.security.BearerTokenAuthenticationFilter;
import com.xinghe.cms.user.dto.UserCreateRequest;
import com.xinghe.cms.user.dto.UserListQuery;
import com.xinghe.cms.user.dto.UserRolesUpdateRequest;
import com.xinghe.cms.user.dto.UserUpdateRequest;
import com.xinghe.cms.user.mapper.UserAuthMapper;
import com.xinghe.cms.user.mapper.row.CurrentUserStatusRow;
import com.xinghe.cms.user.service.UserAdminService;
import com.xinghe.cms.user.service.UserAuditedActions;
import com.xinghe.cms.user.service.UserStatusService;
import com.xinghe.cms.user.vo.UserPageVO;
import com.xinghe.cms.user.vo.UserVO;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.aop.support.AopUtils;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * 员工 5 个新增接口的 HTTP 层回归：真实 DispatcherServlet + Boot 的 Jackson 配置、
 * 公共异常处理器与 A 的认证过滤器，业务服务打桩。
 *
 * <p>覆盖契约 8.1 的类型/未知字段/必填校验、8.2 的查询参数校验、ID 格式、
 * 认证 401 与业务 404/409。</p>
 */
@SpringBootTest
class UserAdminEndpointsHttpTests {

    private static final String TOKEN = "good-token";
    private static final String USERS = "/api/admin/users";
    private static final Set<String> ALL_PERMISSIONS = Set.of(
            "user:list", "user:create", "user:read", "user:update", "user:status",
            "user:assign-role");

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private UserAuditedActions auditedActions;

    @MockitoBean
    private UserAdminService userAdminService;
    @MockitoBean
    private UserStatusService userStatusService;
    @MockitoBean
    private AuthSessionService sessions;
    @MockitoBean
    private UserAuthMapper userAuthMapper;
    /** 权限 AOP / 审计 AOP 都要查库，本机测试无 MySQL，按契约替换为可控桩。 */
    @MockitoBean
    private AuthorizationQueryService authorizationQueryService;
    @MockitoBean
    private AuditLogWriter auditLogWriter;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        when(sessions.resolveIdentity(TOKEN))
                .thenReturn(new AuthSessionService.SessionIdentity(9L, "epoch"));
        when(userAuthMapper.findStatusById(9L))
                .thenReturn(new CurrentUserStatusRow("admin", null, 1));
        when(authorizationQueryService.getForUser(9L))
                .thenReturn(new AuthorizationSnapshot(Set.of(), ALL_PERMISSIONS));
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(BearerTokenAuthenticationFilter.class))
                .build();
    }

    /** 审计步骤必须是 Spring AOP 代理，否则四个写入口会静默漏记审计（DeepSeek 审查 #8）。 */
    @Test
    void auditedActionsAreProxied() {
        assertTrue(AopUtils.isAopProxy(auditedActions),
                "UserAuditedActions 必须由审计切面代理，@AuditLog 才能进入事务内分支");
    }

    private UserVO user() {
        return new UserVO("7", "editor_demo", "演示编辑", null, null, 1,
                List.of(), "2026-11-02T16:00:00.000", "2026-11-02T16:00:00.000");
    }

    /** MockMvc 默认 servletPath 为空，认证过滤器会误判为「非 API 请求」而跳过。 */
    private ResultActions perform(MockHttpServletRequestBuilder request, String path)
            throws Exception {
        return mockMvc.perform(request.servletPath(path)
                .header("Authorization", "Bearer " + TOKEN));
    }

    @Test
    void createUserReturnsFullUserAndNeverEchoesPassword() throws Exception {
        when(userAdminService.createUser(any(UserCreateRequest.class))).thenReturn(user());

        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"editor_demo\",\"password\":\"12345678\","
                                + "\"realName\":\"演示编辑\"}"), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value("7"))
                .andExpect(jsonPath("$.data.username").value("editor_demo"))
                .andExpect(jsonPath("$.data.roles").isArray())
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist());

        verify(userAdminService).createUser(
                new UserCreateRequest("editor_demo", "12345678", "演示编辑", null));
        // 认证过滤器必须按 Token 对应的用户查询数据库状态（DeepSeek 待核实项）。
        verify(userAuthMapper).findStatusById(9L);
    }

    /** 合法 departmentId 的正向用例：字符串 ID 反序列化为 Long 并原样传给 Service。 */
    @Test
    void createUserWithDepartmentIdPassesParsedReferenceToService() throws Exception {
        when(userAdminService.createUser(any(UserCreateRequest.class))).thenReturn(user());

        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"editor_demo\",\"password\":\"12345678\","
                                + "\"realName\":\"演示编辑\",\"departmentId\":\"3\"}"), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value("7"));

        verify(userAdminService).createUser(
                new UserCreateRequest("editor_demo", "12345678", "演示编辑", 3L));
    }

    @Test
    void createUserRejectsInvalidBodiesBeforeEnteringService() throws Exception {
        List<String> invalid = List.of(
                "{}",
                "[]",
                "null",
                "{\"username\":\"u\",\"password\":\"12345678\",\"realName\":\"n\",\"isAdmin\":true}",
                "{\"username\":1,\"password\":\"12345678\",\"realName\":\"n\"}",
                "{\"username\":\"u\",\"password\":12345678,\"realName\":\"n\"}",
                "{\"username\":\"u\",\"password\":\"12345678\",\"realName\":null}",
                "{\"username\":\"u\",\"password\":\"1234567\",\"realName\":\"n\"}",
                "{\"username\":\"   \",\"password\":\"12345678\",\"realName\":\"n\"}",
                "{\"username\":\"u\",\"password\":\"12345678\",\"realName\":\"n\",\"departmentId\":1}",
                "{\"username\":\"u\",\"password\":\"12345678\",\"realName\":\"n\",\"departmentId\":\"0\"}");
        for (String body : invalid) {
            perform(post(USERS).contentType(MediaType.APPLICATION_JSON).content(body), USERS)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400));
        }
        verifyNoInteractions(userAdminService);
    }

    /**
     * 长度按 Unicode 代码点计数（与 DepartmentJson #40 同款修复）：String.length() 返回
     * UTF-16 代码单元，增补平面汉字「𠮷」每字占 2 个 char——64 个扩展汉字
     * raw.length()=128 却 codePointCount=64，恰好等于 username 上限必须放行；
     * realName 100 个代码点放行、101 个拒绝。下限同理：密码 4 个代码点
     * （raw.length()=8）不足 8 位，不能靠代理对凑满下限。
     */
    @Test
    void createAndUpdateCountLengthByCodePointsForSupplementaryCharacters() throws Exception {
        when(userAdminService.createUser(any(UserCreateRequest.class))).thenReturn(user());
        when(userAdminService.updateUser(anyLong(), any(UserUpdateRequest.class))).thenReturn(user());
        String supplementary = "\uD842\uDFB7";

        // username 恰好 64 个代码点：旧实现按 UTF-16 length()=128 会误判超长。
        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + supplementary.repeat(64) + "\",\"password\":\"12345678\","
                                + "\"realName\":\"演示编辑\"}"), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        verify(userAdminService).createUser(
                new UserCreateRequest(supplementary.repeat(64), "12345678", "演示编辑", null));

        // realName 恰好 100 个代码点放行。
        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"editor_demo\",\"password\":\"12345678\","
                                + "\"realName\":\"" + supplementary.repeat(100) + "\"}"), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        verify(userAdminService).createUser(
                new UserCreateRequest("editor_demo", "12345678", supplementary.repeat(100), null));

        // realName 101 个代码点拒绝，且请求不进入 Service。
        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"editor_demo\",\"password\":\"12345678\","
                                + "\"realName\":\"" + supplementary.repeat(101) + "\"}"), USERS)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        // 密码下限：4 个代码点（raw.length()=8）不足 8 位，必须拒绝。
        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"editor_demo\",\"password\":\"" + supplementary.repeat(4) + "\","
                                + "\"realName\":\"n\"}"), USERS)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        // 完整 PUT 同样按代码点计数：100 个代码点的姓名更新放行。
        String path = USERS + "/7";
        perform(put(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"realName\":\"" + supplementary.repeat(100) + "\",\"departmentId\":null}"), path)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value("7"));
        verify(userAdminService).updateUser(7L,
                new UserUpdateRequest(supplementary.repeat(100), null));

        // 仅两次合法创建进入 Service：两个 400 请求都在反序列化阶段被拦截。
        verify(userAdminService, times(2)).createUser(any(UserCreateRequest.class));
    }

    /**
     * additionalProperties=false 单独断言：其它字段全部合法，仅因 roleIds 未知而 400。
     * 公共异常处理器刻意不回显字段名，因此用「请求未进入 Service」证明拒绝点正确。
     */
    @Test
    void createUserRejectsUnknownRoleIdsFieldAlone() throws Exception {
        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"u\",\"password\":\"12345678\","
                                + "\"realName\":\"n\",\"roleIds\":[]}"), USERS)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(userAdminService);
    }

    @Test
    void updateUserRequiresBothFieldsAndRejectsExtras() throws Exception {
        String path = USERS + "/7";
        for (String body : List.of(
                "{\"realName\":\"n\"}",
                "{\"departmentId\":null}",
                "{\"realName\":\"n\",\"departmentId\":null,\"status\":1}",
                "{\"realName\":\"n\",\"departmentId\":\"01\"}",
                "{}")) {
            perform(put(path).contentType(MediaType.APPLICATION_JSON).content(body), path)
                    .andExpect(status().isBadRequest());
        }
        when(userAdminService.updateUser(anyLong(), any(UserUpdateRequest.class))).thenReturn(user());
        perform(put(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"realName\":\"演示编辑\",\"departmentId\":null}"), path)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value("7"));
        verify(userAdminService).updateUser(7L, new UserUpdateRequest("演示编辑", null));
    }

    @Test
    void rolesRejectDuplicatesBadIdsAndUnknownFields() throws Exception {
        String path = USERS + "/7/roles";
        StringBuilder tooMany = new StringBuilder("[");
        for (int i = 1; i <= 101; i++) {
            tooMany.append(i == 1 ? "" : ",").append('"').append(i).append('"');
        }
        tooMany.append(']');
        for (String body : List.of(
                "{}",
                "{\"roleIds\":null}",
                "{\"roleIds\":\"1\"}",
                "{\"roleIds\":[1]}",
                "{\"roleIds\":[\"1\",\"1\"]}",
                "{\"roleIds\":[\"0\"]}",
                "{\"roleIds\":[\"9999999999999999999\"]}",
                "{\"roleIds\":" + tooMany + "}")) {
            perform(put(path).contentType(MediaType.APPLICATION_JSON).content(body), path)
                    .andExpect(status().isBadRequest());
        }
        perform(put(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleIds\":[]}"), path)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(nullValue()));
        verify(userAdminService).replaceRoles(7L, new UserRolesUpdateRequest(List.of()));
    }

    /** 未知字段单独断言：roleIds 本身合法，仅因 extra 未知而 400，且不进入 Service。 */
    @Test
    void rolesRejectUnknownFieldAlone() throws Exception {
        String path = USERS + "/7/roles";
        perform(put(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleIds\":[],\"extra\":1}"), path)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(userAdminService);
    }

    @Test
    void invalidIdsReturn400BeforeEnteringService() throws Exception {
        for (String id : List.of("0", "01", "abc", "1.0", "-1", "99999999999999999999")) {
            String detail = USERS + "/" + id;
            perform(get(detail), detail).andExpect(status().isBadRequest());
            String roles = detail + "/roles";
            perform(put(roles).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"roleIds\":[]}"), roles).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(userAdminService);
    }

    @Test
    void unknownOrInvalidQueryParamsReturn400() throws Exception {
        String[][] invalid = {
                {"foo", "1"}, {"size", "0"}, {"size", "101"}, {"size", "abc"},
                {"current", "0"}, {"current", "01"}, {"status", "2"},
                {"status", "true"}, {"departmentId", "01"},
                {"keyword", "x".repeat(101)},
        };
        for (String[] param : invalid) {
            perform(get(USERS).param(param[0], param[1]), USERS)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400));
        }
        // 19 位页码 * 100 溢出 LIMIT/OFFSET，必须在 Controller 变 400。
        perform(get(USERS).param("current", "9999999999999999999").param("size", "100"), USERS)
                .andExpect(status().isBadRequest());
        verifyNoInteractions(userAdminService);
    }

    /** 未溢出的越界大页码交由 Service 短路返回 200 空分页并保留真实总数，不按 400 拒绝。 */
    @Test
    void hugeButValidNonOverflowingPagePassesThroughToService() throws Exception {
        when(userAdminService.listUsers(any(UserListQuery.class)))
                .thenReturn(new UserPageVO(List.of(), 5L, 1_000_001L, 10L));

        perform(get(USERS).param("current", "1000001").param("size", "10"), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records").isEmpty())
                .andExpect(jsonPath("$.data.total").value(5))
                .andExpect(jsonPath("$.data.current").value(1000001));

        verify(userAdminService).listUsers(new UserListQuery(1_000_001L, 10L, null, null, null));
    }

    @Test
    void listUsersPassesParsedQueryAndReturnsPage() throws Exception {
        when(userAdminService.listUsers(any(UserListQuery.class)))
                .thenReturn(new UserPageVO(List.of(user()), 1L, 2L, 10L));

        perform(get(USERS).param("current", "2").param("size", "10")
                        .param("keyword", "  editor  ")
                        .param("departmentId", "3").param("status", "1"), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.current").value(2))
                .andExpect(jsonPath("$.data.records[0].id").value("7"));

        ArgumentCaptor<UserListQuery> query = ArgumentCaptor.forClass(UserListQuery.class);
        verify(userAdminService).listUsers(query.capture());
        assertEquals(new UserListQuery(2L, 10L, "editor", 3L, 1), query.getValue());
    }

    /**
     * 搜索关键字按 Unicode 代码点计数（老师复审 P2）：创建接口允许保存 100 个
     * 「𠮷」组成的姓名（raw.length()=200），keyword.length() 会把它误判为超长
     * 400；按完整姓名搜索必须放行并原样传给 Service。101 个代码点仍拒绝。
     */
    @Test
    void keywordCountsLengthByCodePointsForSupplementaryCharacters() throws Exception {
        when(userAdminService.listUsers(any(UserListQuery.class)))
                .thenReturn(new UserPageVO(List.of(user()), 1L, 1L, 10L));
        String keyword = "\uD842\uDFB7".repeat(100);

        perform(get(USERS).param("keyword", keyword), USERS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1));

        ArgumentCaptor<UserListQuery> query = ArgumentCaptor.forClass(UserListQuery.class);
        verify(userAdminService).listUsers(query.capture());
        assertEquals(new UserListQuery(1L, 10L, keyword, null, null), query.getValue());

        // 101 个代码点的增补平面字符超出上限；raw.length()=101 的 BMP 字符串同样拒绝，
        // 证明收紧的不是「更宽松的 UTF-16」而是同一字符语义下的两条边界。
        perform(get(USERS).param("keyword", "\uD842\uDFB7".repeat(101)), USERS)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        perform(get(USERS).param("keyword", "x".repeat(101)), USERS)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        verify(userAdminService, times(1)).listUsers(any(UserListQuery.class));
    }

    @Test
    void missingTokenReturns401BeforeEnteringService() throws Exception {
        mockMvc.perform(get(USERS).servletPath(USERS))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(userAdminService);
    }

    /** P1 权限回归：普通员工无任何功能权限时调用员工接口必须 403，业务服务不得执行。 */
    @Test
    void missingPermissionReturns403WithoutEnteringService() throws Exception {
        when(authorizationQueryService.getForUser(9L))
                .thenReturn(new AuthorizationSnapshot(Set.of(), Set.of()));

        perform(get(USERS), USERS)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        verifyNoInteractions(userAdminService);
    }

    @Test
    void getUserMapsNotFoundTo404AndCreateConflictTo409() throws Exception {
        String detail = USERS + "/7";
        doThrow(new BusinessException(ResultCode.NOT_FOUND, "员工不存在"))
                .when(userAdminService).getUser(7L);
        perform(get(detail), detail)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        doThrow(new BusinessException(ResultCode.CONFLICT, "登录账号已存在"))
                .when(userAdminService).createUser(any(UserCreateRequest.class));
        perform(post(USERS).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"dup\",\"password\":\"12345678\",\"realName\":\"姓名\"}"),
                USERS)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    /** 停用方向的撤销失败：数据库已提交但接口必须 500，公共异常处理器不得伪装成 200（契约 7.2）。 */
    @Test
    void statusRevokeFailureMapsTo500InsteadOfFakingSuccess() throws Exception {
        String path = USERS + "/7/status";
        doThrow(new IllegalStateException("Redis 不可用"))
                .when(userStatusService).changeStatus(7L, 0);

        perform(put(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":0}"), path)
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500));

        verify(userStatusService).changeStatus(7L, 0);
    }

    @Test
    void listUsersRejectsDuplicateQueryParams() throws Exception {
        for (String[] pair : new String[][]{
                {"status", "1", "0"},
                {"departmentId", "1", "2"},
                {"keyword", "a", "b"},
                {"current", "1", "2"},
                {"size", "10", "20"}
        }) {
            perform(get(USERS).param(pair[0], pair[1], pair[2]), USERS)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400));
        }
        verifyNoInteractions(userAdminService);
    }

    @Test
    void userDetailAndWriteEndpointsRejectUnknownQueryParams() throws Exception {
        perform(post(USERS).param("unexpected", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"12345678\",\"realName\":\"爱丽丝\"}"),
                USERS)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        perform(get(USERS + "/7").param("unexpected", "1"), USERS + "/7")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        perform(put(USERS + "/7").param("unexpected", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"realName\":\"爱丽丝\",\"departmentId\":null}"),
                USERS + "/7")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        perform(put(USERS + "/7/roles").param("unexpected", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleIds\":[\"2\"]}"),
                USERS + "/7/roles")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        perform(put(USERS + "/7/status").param("unexpected", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":0}"),
                USERS + "/7/status")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(userAdminService, userStatusService);
    }
}
