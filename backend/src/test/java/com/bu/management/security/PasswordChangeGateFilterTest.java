package com.bu.management.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.bu.management.entity.User;
import com.bu.management.mapper.UserMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 强制改密门禁：flag=1 时业务 API 403、认证/健康放行、flag=0 正常。
 */
@ExtendWith(MockitoExtension.class)
class PasswordChangeGateFilterTest {

    @Mock
    private UserMapper userMapper;

    @Test
    @DisplayName("flag=1 的业务请求：403 且不进入业务链")
    void blocksBusinessApiWhenChangeRequired() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setPasswordChangeRequired(1);
        when(userMapper.selectById(5L)).thenReturn(user);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);
        MockHttpServletRequest request = request("/api/users", 5L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("PASSWORD_CHANGE_REQUIRED");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("正常活跃用户（即使 flag=1）访问改密接口放行")
    void allowsAuthAndHealth() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setStatus(1);
        user.setPasswordChangeRequired(1);
        when(userMapper.selectById(5L)).thenReturn(user);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);
        MockHttpServletRequest request = request("/api/auth/change-password", 5L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("已禁用账号访问 /api/auth/change-password 与 /api/auth/my-menus 均返回 401")
    void blocksDisabledUserOnChangePasswordAndMenus() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setStatus(0);
        user.setPasswordChangeRequired(1);
        when(userMapper.selectById(5L)).thenReturn(user);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);

        for (String uri : new String[]{"/api/auth/change-password", "/api/auth/my-menus", "/api/auth/my-menu-tree"}) {
            MockHttpServletRequest request = request(uri, 5L);
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(request, response, chain);

            assertThat(response.getStatus()).as("URI %s", uri).isEqualTo(401);
            assertThat(chain.getRequest()).as("URI %s", uri).isNull();
        }
    }

    @Test
    @DisplayName("flag=1 时 /api/auth/register 也被拦，不能借注册绕过强制改密")
    void blocksRegisterWhenChangeRequired() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setPasswordChangeRequired(1);
        when(userMapper.selectById(5L)).thenReturn(user);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);
        MockHttpServletRequest request = request("/api/auth/register", 5L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("flag=0 正常放行")
    void allowsWhenNoChangeRequired() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setStatus(1);
        user.setPasswordChangeRequired(0);
        when(userMapper.selectById(5L)).thenReturn(user);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);
        MockHttpServletRequest request = request("/api/tasks", 5L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("账号已删除（user == null）：返回 401 且不进入业务链")
    void blocksDeletedUserWith401() throws Exception {
        when(userMapper.selectById(5L)).thenReturn(null);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);
        MockHttpServletRequest request = request("/api/tasks", 5L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("401");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("账号已禁用（status == 0）：返回 401 且不进入业务链")
    void blocksDisabledUserWith401() throws Exception {
        User user = new User();
        user.setId(5L);
        user.setStatus(0);
        user.setPasswordChangeRequired(0);
        when(userMapper.selectById(5L)).thenReturn(user);
        PasswordChangeGateFilter filter = new PasswordChangeGateFilter(userMapper);
        MockHttpServletRequest request = request("/api/tasks", 5L);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("401");
        assertThat(chain.getRequest()).isNull();
    }

    private static MockHttpServletRequest request(String uri, Long userId) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setAttribute("userId", userId);
        return request;
    }
}
