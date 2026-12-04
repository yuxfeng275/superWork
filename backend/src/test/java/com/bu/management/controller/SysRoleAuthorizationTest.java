package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bu.management.entity.SysRole;
import com.bu.management.exception.GlobalExceptionHandler;
import com.bu.management.mapper.SysMenuMapper;
import com.bu.management.mapper.SysPermissionMapper;
import com.bu.management.mapper.SysRoleMapper;
import com.bu.management.mapper.SysRoleMenuMapper;
import com.bu.management.mapper.SysRolePermissionMapper;
import com.bu.management.mapper.SysUserRoleMapper;
import com.bu.management.service.SysRoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SysRoleAuthorizationTest {

    private final SysRoleMapper roles = mock(SysRoleMapper.class);
    private final SysRoleMenuMapper menus = mock(SysRoleMenuMapper.class);
    private final SysRolePermissionMapper permissions = mock(SysRolePermissionMapper.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        SysUserRoleMapper users = mock(SysUserRoleMapper.class);
        SysRoleService service = new SysRoleService(users, mock(SysMenuMapper.class),
                menus, permissions, mock(SysPermissionMapper.class));
        ReflectionTestUtils.setField(service, "baseMapper", roles);
        mvc = MockMvcBuilders.standaloneSetup(new SysRoleController(service, users))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void nonexistentRoleReadsAndWritesReturn404BeforeTouchingAssociations() throws Exception {
        String assignment = """
                {"roleId":127,"menuIds":[3],"permissionIds":[8],"dataScope":"SELF"}
                """;
        mvc.perform(get("/api/system/roles/127/authorization"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
        mvc.perform(post("/api/system/roles/authorization/assign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(assignment))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
        mvc.perform(post("/api/system/roles/permissions/assign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(assignment))
                .andExpect(status().isNotFound());
        verifyNoInteractions(menus, permissions);
    }

    @Test
    void existingDepartmentScopeRoundTripsExactDepartmentValue() throws Exception {
        SysRole role = new SysRole();
        role.setId(128L);
        role.setDataScope("DEPT");
        role.setDataScopeValue("12,18");
        when(roles.selectById(128L)).thenReturn(role);
        when(roles.selectByIdForUpdate(128L)).thenReturn(role);

        mvc.perform(get("/api/system/roles/128/authorization"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dataScope").value("DEPT"))
                .andExpect(jsonPath("$.dataScopeValue").value("12,18"));
        mvc.perform(post("/api/system/roles/authorization/assign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roleId":128,"menuIds":[3],"permissionIds":[8],
                                 "dataScope":"DEPT","dataScopeValue":"12,18"}
                                """))
                .andExpect(status().isOk());

        verify(roles).updateById(role);
        assertThat(role.getDataScope()).isEqualTo("DEPT");
        assertThat(role.getDataScopeValue()).isEqualTo("12,18");
    }
}
