package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.entity.AiFile;
import com.bu.management.entity.ProjectFact;
import com.bu.management.mapper.AiFileMapper;
import com.bu.management.service.objectstore.ObjectStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 统一空间：文件投递与原始读取。
 *
 * <p>一次投递做四件事，顺序固定：
 * <ol>
 *   <li>按项目写权限校验（{@link ProjectFactAccessGuard#canWrite}）；</li>
 *   <li>算 sha256，命中同项目同哈希则复用已有文件行（不重复存原文）；</li>
 *   <li>原文写入 {@link ObjectStore}（键只由 projectId + sha256 决定，天然幂等）；</li>
 *   <li>写一条 {@code FILE_UPLOAD} 事实，source_ref = {@code file:<id>}，让夜间任务能取到证据。</li>
 * </ol>
 *
 * <p>刻意不做的事：不解析正文入库（原文只在对象存储，事实层只留摘要）、不自动归类到其他项目、
 * 不在这里判断「这份文件值不值得让 Agent 看」——那是候选筛选的事。
 *
 * @author BU Team
 * @since 2026-11-21
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiFileService {

    /** 摘要里最多带多少字符的文本开头（只对文本类文件）。 */
    private static final int TEXT_HEAD_CHARS = 400;

    /** 判定「文本类」的扩展名，仅用于生成摘要，不影响存储。 */
    private static final List<String> TEXT_EXTENSIONS = List.of(
            "txt", "md", "csv", "json", "log", "sql", "yml", "yaml", "xml", "html");

    /** 一次投递的结果：文件行 + 事实行 + 是否命中已有文件。 */
    public record StoredFile(AiFile file, Long factId, boolean deduped) {
    }

    /** 投递箱覆盖的事实回执字段；为 null 时沿用统一入口默认摘要。 */
    public record FactDetails(String title, String body, LocalDateTime happenedAt, String visibility,
                              boolean userSuppliedContent) {
    }

    private final AiFileMapper fileMapper;

    private final ObjectStore objectStore;

    private final ProjectFactAccessGuard accessGuard;

    private final ProjectFactService factService;

    private final ProjectFactPolicy factPolicy;

    private final FileUploadLockService uploadLock;

    @Value("${ai.file.max-mb:50}")
    private int maxFileMb;

    /**
     * 投递一份文件。
     *
     * @param userId    投递人
     * @param projectId 归属项目
     * @param filename  原始文件名
     * @param in        内容流（调用方负责关闭）
     * @param source    UPLOAD / EMAIL / SYNC_DIR / AGENT
     * @param sourceRef 邮件 id / 目录路径 / run 号
     * @param sizeHint  已知字节数，未知传 -1
     */
    public StoredFile store(Long userId, Long projectId, String filename, InputStream in,
                            String contentType, long sizeHint, String source, String sourceRef) {
        if (projectId == null) {
            throw new IllegalArgumentException("项目 ID 不能为空");
        }
        if (!accessGuard.canWrite(userId, projectId)) {
            throw new IllegalArgumentException("无权向该项目投递文件");
        }
        if (in == null) {
            throw new IllegalArgumentException("文件内容为空");
        }
        long maxBytes = Math.max(1, maxFileMb) * 1024L * 1024L;
        if (sizeHint > maxBytes) {
            throw new IllegalArgumentException("文件超过上限 " + maxFileMb + "MB");
        }

        Path tmp = null;
        try {
            tmp = Files.createTempFile("ai-file-", ".part");
            long size = Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (size > maxBytes) {
                throw new IllegalArgumentException("文件超过上限 " + maxFileMb + "MB");
            }
            if (size <= 0) {
                throw new IllegalArgumentException("文件内容为空");
            }
            String sha = sha256(tmp);
            String safeName = normalizeName(filename);
            String mime = StringUtils.hasText(contentType) ? contentType : guessContentType(safeName);

            // 流已落临时文件、摘要已算完；进入两条上传入口共享的项目行临界区。
            Path local = tmp;
            return uploadLock.runLocked(projectId, () -> {
                try {
                    return storeLocked(userId, projectId, safeName, local, mime, size, sha,
                            source, sourceRef, null);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            // 对外只给稳定短文案；上游存储/数据库的响应细节不拼进异常或日志。
            log.error("文件投递失败：projectId={} userId={} type={} cause={}", projectId, userId,
                    e.getClass().getSimpleName(),
                    e.getCause() == null ? "-" : e.getCause().getClass().getSimpleName());
            throw new IllegalStateException("文件投递失败", e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响投递结果
                }
            }
        }
    }

    /**
     * 仅供同包投递箱调用：调用方必须已持有 projectId 的 uploadLock 事务。
     * 不再次获取项目锁，避免同一临界区重复包装。
     */
    StoredFile storeStagedInLock(Long userId, Long projectId, String safeName, Path staged,
            long size, String sha, String contentType, String source, String sourceRef,
            FactDetails factDetails) {
        String mime = StringUtils.hasText(contentType) ? contentType : guessContentType(safeName);
        try {
            return storeLocked(userId, projectId, safeName, staged, mime, size, sha,
                    source, sourceRef, factDetails);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("文件投递失败：projectId={} userId={} type={} cause={}", projectId, userId,
                    e.getClass().getSimpleName(),
                    e.getCause() == null ? "-" : e.getCause().getClass().getSimpleName());
            throw new IllegalStateException("文件投递失败", e);
        }
    }

    private StoredFile storeLocked(Long userId, Long projectId, String safeName, Path local,
            String mime, long size, String sha, String source, String sourceRef,
            FactDetails factDetails) throws Exception {
        if (!accessGuard.canWrite(userId, projectId)) {
            throw new IllegalArgumentException("无权向该项目投递文件");
        }
        AiFile existing = findExisting(projectId, sha);
        if (existing == null
                && !factPolicy.canSeeFileContentBySha(userId, projectId, sha)) {
            // 没有 ai_file 行时，旧 file:<projectId>:<sha> 事实仍可能更窄；写入对象前拒绝。
            throw new IllegalArgumentException("无权使用该文件");
        }
        ProjectFact historicalForOwner = existing == null
                ? factService.find(ProjectFactService.SOURCE_FILE_UPLOAD,
                        "file:" + projectId + ":" + sha)
                : null;
        Long newFileOwner = historicalForOwner != null && historicalForOwner.getActorId() != null
                ? historicalForOwner.getActorId() : userId;
        boolean deduped = existing != null;
        AiFile target;
        if (deduped) {
            ensureExistingFileVisible(userId, projectId, existing);
            target = existing;
            // 元数据在、对象不在（上次中断或对象存储丢失）时按原键补写；老扩展名照旧使用。
            ensureObjectStored(target, local, mime, sha, size);
            target.setUpdatedAt(LocalDateTime.now());
            fileMapper.updateById(target);
            log.info("文件去重命中：projectId={} fileId={} sha={}", projectId, target.getId(), sha);
        } else {
            // 先落原文再插元数据：任何一行可见的元数据都应对应一份已写入的对象。
            String objectKey = objectKey(projectId, sha);
            objectStore.put(objectKey, local, mime);
            target = new AiFile();
            target.setProjectId(projectId);
            target.setOwnerUserId(newFileOwner);
            target.setFilename(safeName);
            target.setContentType(mime);
            target.setSizeBytes(size);
            target.setSha256(sha);
            target.setObjectKey(objectKey);
            target.setSource(StringUtils.hasText(source) ? source : "UPLOAD");
            target.setSourceRef(sourceRef);
            target.setVisibility(ProjectFactService.VISIBILITY_PROJECT);
            target.setCreatedAt(LocalDateTime.now());
            target.setUpdatedAt(LocalDateTime.now());
            try {
                fileMapper.insert(target);
            } catch (DuplicateKeyException duplicate) {
                // 并发投递同项目同 sha：唯一键只会放行一行，输家回读赢家，仍返回同一份档案。
                AiFile winner = findExisting(projectId, sha);
                if (winner == null) {
                    throw duplicate;
                }
                ensureExistingFileVisible(userId, projectId, winner);
                target = winner;
                deduped = true;
                ensureObjectStored(target, local, mime, sha, size);
                target.setUpdatedAt(LocalDateTime.now());
                fileMapper.updateById(target);
                log.info("文件并发去重命中：projectId={} fileId={} sha={}",
                        projectId, target.getId(), sha);
            }
        }

        String digestText = digestText(target, local);
        String factTitle = target.getFilename();
        LocalDateTime factHappenedAt = LocalDateTime.now();
        String factVisibility = target.getVisibility();
        if (factDetails != null) {
            if (StringUtils.hasText(factDetails.title())) {
                factTitle = factDetails.title();
            }
            digestText = factDetails.body();
            if (factDetails.happenedAt() != null) {
                factHappenedAt = factDetails.happenedAt();
            }
            if (StringUtils.hasText(factDetails.visibility())) {
                factVisibility = factDetails.visibility();
            }
        }
        // 已有事实必须按真正请求者比较本次范围；只有真正没有事实的旧档案才用原投递人补齐。
        Long ownerUserId = target.getOwnerUserId() == null ? userId : target.getOwnerUserId();
        ProjectFact existingFileFact = factService.find(ProjectFactService.SOURCE_FILE_UPLOAD,
                "file:" + target.getId());
        String legacyRef = "file:" + projectId + ":" + sha;
        ProjectFact existingLegacyFact = factService.find(ProjectFactService.SOURCE_FILE_UPLOAD,
                legacyRef);
        if (existingFileFact == null && existingLegacyFact != null) {
            // 混合历史：canonical 档案已存在但只有 legacy 事实，复用原稳定事实 ID。
            if (existingLegacyFact.getId() == null) {
                throw new IllegalStateException("历史文件事实缺少 ID");
            }
            if (factDetails != null) {
                // 即使没写备注，也要让显式范围/他人更窄请求走同一范围判定；
                // userSuppliedContent 只控制标题/正文是否更新。
                factService.appendManual(projectId, ProjectFactService.SOURCE_FILE_UPLOAD,
                        legacyRef, userId, factHappenedAt, factTitle, digestText,
                        factVisibility, factDetails.userSuppliedContent());
            }
            ProjectFact visible = factService.findVisibleById(userId, projectId,
                    existingLegacyFact.getId());
            if (visible == null || visible.getId() == null) {
                throw new IllegalStateException("历史文件事实不可核对");
            }
            return new StoredFile(target, visible.getId(), deduped);
        }
        Long factActor = existingFileFact == null && existingLegacyFact == null
                ? ownerUserId : userId;
        factService.upsertFileFact(projectId, factActor, target.getId(),
                factTitle, digestText, factHappenedAt, factVisibility,
                factDetails != null && factDetails.userSuppliedContent());
        // 即使这次是「内容未变、更新 0 行」，也要按当前 actor 回读同一可见 factId。
        ProjectFact storedFact = factService.find(ProjectFactService.SOURCE_FILE_UPLOAD,
                "file:" + target.getId());
        ProjectFact visible = storedFact == null ? null
                : factService.findVisibleById(userId, projectId, storedFact.getId());
        if (visible == null || visible.getId() == null) {
            throw new IllegalStateException("文件事实未落库：fileId=" + target.getId());
        }
        return new StoredFile(target, visible.getId(), deduped);
    }

    /**
     * 列表：项目准入 + 文件可见性条件在 SQL 里先于 LIMIT 生效。
     *
     * <p>PROJECT / 缺省老值按项目读；OWNER 只匹配档案原投递人；PRIVATE_COMPANY 仅原投递人
     * 或现有可证明的项目负责人/管理角色。未知口径保守排除。
     */
    public List<AiFile> list(Long userId, Long projectId, int limit) {
        if (!factPolicy.canRead(userId, projectId)) {
            throw new IllegalArgumentException("无权查看该项目文件");
        }
        boolean includePrivateCompany = factPolicy.canSeePrivateCompanyFile(userId, projectId);
        int size = limit <= 0 ? 20 : Math.min(limit, 100);
        return fileMapper.selectVisibleByProject(projectId, userId, includePrivateCompany, size);
    }

    /**
     * 仅列出项目可共享（PROJECT 级）文件：要求文件本体与全部关联 FILE_UPLOAD 事实均非 OWNER/PRIVATE_COMPANY。
     */
    public List<AiFile> listProjectShareable(Long userId, Long projectId, int limit) {
        if (!factPolicy.canRead(userId, projectId)) {
            throw new IllegalArgumentException("无权查看该项目文件");
        }
        int size = limit <= 0 ? 20 : Math.min(limit, 100);
        return fileMapper.selectProjectShareableByProject(projectId, size);
    }

    /** 读原文；可见性检查必须在打开 ObjectStore 之前完成。 */
    public DownloadedFile download(Long userId, Long fileId) {
        AiFile file = fileMapper.selectById(fileId);
        if (file == null || file.getDeletedAt() != null) {
            throw new IllegalArgumentException("文件不存在");
        }
        if (!factPolicy.canReadFileContent(userId, file.getProjectId(), file)) {
            throw new IllegalArgumentException("无权读取该文件");
        }
        try {
            return new DownloadedFile(file, objectStore.open(file.getObjectKey()));
        } catch (Exception e) {
            throw new IllegalStateException("读取文件失败：" + e.getMessage(), e);
        }
    }

    /** 下载结果：元数据 + 内容流。 */
    public record DownloadedFile(AiFile file, InputStream content) {
    }

    /** 既有档案在读取对象/返回 IDs 前先按文件与事实的较窄可见性检查。 */
    private void ensureExistingFileVisible(Long userId, Long projectId, AiFile file) {
        if (!factPolicy.canSeeFileContent(userId, projectId, file)) {
            throw new IllegalArgumentException("无权使用该文件");
        }
    }

    private AiFile findExisting(Long projectId, String sha) {
        return fileMapper.selectOne(new LambdaQueryWrapper<AiFile>()
                .eq(AiFile::getProjectId, projectId)
                .eq(AiFile::getSha256, sha)
                .isNull(AiFile::getDeletedAt)
                .last("limit 1"));
    }

    /**
     * 确认已有元数据对应的对象真的可读；只有对象被明确判定为不存在时才按原键补写。
     *
     * <p>只在去重命中时调用：新投递先 {@code put} 再插元数据，失败重试可能留下「元数据已提交、
     * 对象没写成」的历史状态。补写沿用旧键（可能带老扩展名），不重算键、不改 filename。
     * 权限、超时、存储故障等无法判断的情况直接抛出，交给调用方按失败处理，不盲目覆盖。
     */
    private void ensureObjectStored(AiFile file, Path local, String fallbackContentType,
            String expectedSha, long expectedSize) throws Exception {
        String key = file.getObjectKey();
        if (!StringUtils.hasText(key)) {
            throw new IllegalStateException("文件缺少对象键：fileId=" + file.getId());
        }
        if (objectStore.isMissing(key)) {
            log.info("对象明确不存在，按原键补写：fileId={} key={}", file.getId(), key);
            objectStore.put(key, local, StringUtils.hasText(file.getContentType())
                    ? file.getContentType() : fallbackContentType);
            return;
        }
        verifyStoredObject(key, expectedSha, expectedSize);
    }

    /**
     * 流式校验已有对象：最多读到期望长度 + 1 字节，边读边算 sha256。
     *
     * <p>长度、sha 或中途读取只要有一项不符就抛错；不重写对象、不写事实、不向调用方报成功。
     * 期望长度来自本次输入的实际字节数，避免对超大/持续流无限读取。
     */
    private void verifyStoredObject(String key, String expectedSha, long expectedSize) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = 0;
        byte[] buffer = new byte[8192];
        try (InputStream in = objectStore.open(key)) {
            while (total <= expectedSize) {
                long remaining = expectedSize - total;
                int toRead = (int) Math.min((long) buffer.length, remaining + 1);
                int read = in.read(buffer, 0, toRead);
                if (read < 0) {
                    break;
                }
                total += read;
                if (total > expectedSize) {
                    throw new IllegalStateException("对象长度与元数据不一致");
                }
                digest.update(buffer, 0, read);
            }
        }
        if (total != expectedSize) {
            throw new IllegalStateException("对象长度与元数据不一致");
        }
        if (!toHex(digest.digest()).equalsIgnoreCase(expectedSha)) {
            throw new IllegalStateException("对象内容与元数据不一致");
        }
    }

    /** 摘要文本：文件名 + 大小 + 文本类文件的开头；绝不把原文整段塞进事实层。 */
    private String digestText(AiFile file, Path local) {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(file.getSource()).append("] ")
                .append(file.getFilename())
                .append("（").append(humanSize(file.getSizeBytes())).append('）');
        String ext = extension(file.getFilename());
        if (TEXT_EXTENSIONS.contains(ext)) {
            try (InputStream in = Files.newInputStream(local)) {
                byte[] buf = in.readNBytes(TEXT_HEAD_CHARS * 4);
                String text = new String(buf, StandardCharsets.UTF_8)
                        .replaceAll("\\s+", " ").trim();
                if (text.length() > TEXT_HEAD_CHARS) {
                    text = text.substring(0, TEXT_HEAD_CHARS) + "…";
                }
                if (!text.isEmpty()) {
                    sb.append("：").append(text);
                }
            } catch (IOException e) {
                log.debug("摘要读取文本失败：{}", e.getMessage());
            }
        }
        return sb.toString();
    }

    private String objectKey(Long projectId, String sha) {
        return projectId + "/" + sha.substring(0, 2) + "/" + sha;
    }

    private String normalizeName(String filename) {
        String name = StringUtils.hasText(filename) ? filename.strip() : "未命名文件";
        name = name.replaceAll("[\\\\/\\r\\n\\t]", "_");
        return name.length() > 200 ? name.substring(0, 200) : name;
    }

    private String guessContentType(String filename) {
        String ext = extension(filename);
        return switch (ext) {
            case "txt", "md", "log", "csv" -> "text/plain";
            case "json" -> "application/json";
            case "pdf" -> "application/pdf";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> "application/octet-stream";
        };
    }

    private static String extension(String filename) {
        if (!StringUtils.hasText(filename)) {
            return "";
        }
        String name = filename.strip();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return ext.length() > 8 ? "" : ext;
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0));
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) != -1) {
                digest.update(buf, 0, read);
            }
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }
}
