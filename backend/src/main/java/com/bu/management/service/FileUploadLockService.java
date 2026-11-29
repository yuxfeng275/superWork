package com.bu.management.service;

import com.bu.management.entity.Project;
import com.bu.management.mapper.ProjectMapper;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 文件上传的唯一写入临界区：锁同一项目行，授权读取与对象/旧文件写入、事实落库、回执
 * 在同一事务里串行排序，commit 后才释放。
 *
 * <p>调用方先把上传流写临时文件/算摘要，再进入本临界区，避免长时间持锁。
 * 事务隔离用 READ_COMMITTED，项目行使用 SELECT ... FOR UPDATE 当前读；两条上传入口
 * 共享本组件，不各自加锁。
 */
@Service
public class FileUploadLockService {

    private final ProjectMapper projectMapper;
    private final TransactionTemplate transactionTemplate;

    public FileUploadLockService(ProjectMapper projectMapper,
            PlatformTransactionManager transactionManager) {
        this.projectMapper = projectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 在项目行锁内执行上传临界区；异常回滚并释放锁。
     */
    public <T> T runLocked(Long projectId, Supplier<T> action) {
        if (projectId == null) {
            throw new IllegalArgumentException("项目 ID 不能为空");
        }
        return transactionTemplate.execute(status -> {
            Project project = projectMapper.selectByIdForUpdate(projectId);
            if (project == null) {
                throw new IllegalArgumentException("项目不存在");
            }
            return action.get();
        });
    }
}
